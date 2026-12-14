#pragma once

#include <QObject>
#include <QProcess>
#include <QVariantMap>
#include <QDir>
#include <QFileInfo>
#ifdef JRC_WORKBENCH_VERIFICATION
#include <QSaveFile>
#endif
#include <QCoreApplication>
#include <QJsonDocument>
#include <QJsonObject>
#include <QCryptographicHash>
#include <QTimer>
#include <QElapsedTimer>
#include "backend/identitymanager.h"
#include "TransferBridge.hpp"
#include "FileControlProof.hpp"

class LocalAccess : public QObject {
    Q_OBJECT
    Q_PROPERTY(QVariantMap state READ state NOTIFY stateChanged)
    Q_PROPERTY(QVariantMap transferState READ transferState NOTIFY transferChanged)
    Q_PROPERTY(bool busy READ busy NOTIFY busyChanged)
public:
    explicit LocalAccess(QObject* parent = nullptr)
        : QObject(parent), transfers(process,[this] { emit transferChanged(); }) {
        transfers.addControlProof = [this](QVariantMap& command){ fileProof.attach(command); };
        // Status drives Tailscale recovery and receiver startup. It must keep
        // running with no visible windows and no Qt Quick animation clock.
        retryTimer.setSingleShot(true);
        connect(&retryTimer, &QTimer::timeout, this, &LocalAccess::initialize);
        connect(qApp, &QCoreApplication::aboutToQuit, this, [this] {
            shuttingDown = true;
            retryTimer.stop();
            statusPoll.stop();
            replyDeadline.stop();
        });
        statusPoll.setInterval(2000);
        connect(&statusPoll, &QTimer::timeout, this, [this] {
            if (!shuttingDown && !waiting) request({{"command",QStringLiteral("status")}});
        });
        connect(this, &LocalAccess::stateChanged, this, [this] {
            const int interval = values.value("starting").toBool() || values.value("syncing").toBool() ? 500 : 2000;
            if (statusPoll.interval() != interval) statusPoll.setInterval(interval);
        });
        replyDeadline.setSingleShot(true);
        connect(&replyDeadline,&QTimer::timeout,this,[this] {
            if (waiting && !shuttingDown && process.state()==QProcess::Running) {
                fail(QStringLiteral("本机访问组件长时间无响应，正在重启。"));
                process.kill();
            }
        });
        connect(&process, &QProcess::readyReadStandardOutput, this, [this] {
            buffer += process.readAllStandardOutput();
            // The helper may return account and transfer snapshots in the same read.
            for (;;) {
                const auto newline = buffer.indexOf('\n');
                if ((newline < 0 ? buffer.size() : newline) > 4 * 1024 * 1024) {
                    process.kill();
                    fail(QStringLiteral("本机访问组件返回异常。"));
                    return;
                }
                if (newline < 0) break;
                const auto line = buffer.left(newline);
                buffer.remove(0,newline+1);
                QJsonParseError error;
                const auto response = QJsonDocument::fromJson(line,&error);
                const bool transfer = response.object().value("transfer").toBool();
                if (error.error != QJsonParseError::NoError || !response.isObject() || (!transfer && line.size() > 131072)) {
                    process.kill();
                    fail(QStringLiteral("无法读取本机访问状态。"));
                    return;
                }
                if (transfer) {
                    auto update = response.object().toVariantMap();
                    // Directory pages are one-shot events. Keep potentially
                    // sensitive names out of the persistent transfer snapshot.
                    // Install a refreshed session before QML reissues the directory read.
                    if (update.contains("fileChallenges"))
                        fileProof.update(update.take("fileChallenges").toMap());
                    const auto page = update.take("browser").toMap();
                    transfers.accept(update);
                    if (!page.isEmpty() && !shuttingDown) emit transferBrowser(page);
                    continue;
                }
                replyDeadline.stop();
                const auto command = inFlight;
                inFlight.clear();
                waiting = false;
                if (healthy.isValid() && healthy.elapsed() >= 15000) failures=0;
                if (!healthy.isValid()) healthy.start();
                auto updated = response.object().toVariantMap();
                fileProof.update(updated.take("fileChallenges").toMap());
                updated.insert("fileProofVersions",fileProof.versions());
                transfers.setEnabled(!shuttingDown && updated.value("loggedIn").toBool() && pending.value("command").toString() != "logout");
                const bool different = values != updated;
                if (different) { values = updated; emit stateChanged(); }
                // A click during background polling is queued, rather than silently dropped.
                if (!pending.isEmpty()) { auto next = pending; pending.clear(); send(next); }
                updateBusy();
                if (different || command != QStringLiteral("status")) emit changed();
            }
        });
        connect(&process, &QProcess::readyReadStandardError, this, [this] { process.readAllStandardError(); });
        connect(&process, &QProcess::errorOccurred, this, [this](QProcess::ProcessError error) {
            if (error == QProcess::FailedToStart) {
                const bool missing = !QFileInfo(process.program()).isFile();
                scheduleRestart(missing ? QStringLiteral("未找到本机访问组件，请检查应用文件。")
                                        : QStringLiteral("本机访问组件启动失败，请检查文件权限。"),
                                missing ? 3 : 6);
            }
        });
        connect(&process, qOverload<int,QProcess::ExitStatus>(&QProcess::finished), this,
                [this] { scheduleRestart(QStringLiteral("本机访问组件已停止。"), -1); });
    }

    ~LocalAccess() override {
        shuttingDown=true;
        retryTimer.stop();
        statusPoll.stop();
        transfers.setEnabled(false);
        process.disconnect(this);
        process.closeWriteChannel();
        // The UI is gone. Give the owned helper time to release the display,
        // drain the host and finish the last account-cache write before fallback.
        if (process.state() != QProcess::NotRunning && !process.waitForFinished(18000)) {
            process.kill();
            process.waitForFinished(1000);
        }
    }

    QVariantMap state() const { return values; }
    QVariantMap transferState() const { return transfers.state(); }
    bool busy() const { return interactiveBusy; }

    Q_INVOKABLE bool sendFiles(const QString& address, const QVariantList& urls, const QString& id,
                               const QString& inbox, const QString& destination = QString()) {
        return transfers.sendFiles(address,urls,id,inbox,destination);
    }
    Q_INVOKABLE bool pasteFiles(const QString& address, const QString& id, const QString& inbox,
                                const QString& destination = QString()) {
        return transfers.paste(address,id,inbox,destination);
    }
    Q_INVOKABLE bool browseFiles(const QString& side, const QString& path, int offset, const QString& address,
                                 const QString& id, const QString& serial) {
        return transfers.browse(side,path,offset,address,id,serial);
    }
    Q_INVOKABLE bool transferPaths(bool pull, const QString& address, const QVariantList& paths,
                                  const QString& id, const QString& inbox, const QString& destination) {
        return transfers.transferPaths(pull,address,paths,id,inbox,destination);
    }
    Q_INVOKABLE void requestRemoteCopy(const QString& address, const QString& id) { transfers.requestCopy(address,id); }
    Q_INVOKABLE bool transferAction(const QString& action, const QString& id) { return transfers.action(action,id); }
    Q_INVOKABLE bool chooseInbox(const QUrl& folder) { return transfers.chooseInbox(folder); }
    Q_INVOKABLE bool resetInbox() { return transfers.resetInbox(); }
    Q_INVOKABLE bool openInbox(const QString& job) { return transfers.openInbox(job); }
    Q_INVOKABLE void setTransferContext(const QString& address, bool control, bool congested) {
        transfers.setContext(address,control,congested);
    }

    Q_INVOKABLE void retryNow() {
        if (shuttingDown || process.state() != QProcess::NotRunning || !values.value("helperUnavailable").toBool()) return;
        failures = 0;
        initialize();
    }

    Q_INVOKABLE void refreshAfterWake() {
        if (shuttingDown) return;
        if (retryTimer.isActive()) initialize();
        else if (process.state() == QProcess::Running) {
            refreshNetwork = true;
            if (!waiting) request({{"command",QStringLiteral("status")}});
        }
    }

    Q_INVOKABLE void initialize() {
        if (shuttingDown || process.state() != QProcess::NotRunning) return;
        retryTimer.stop();
        if (!statusPoll.isActive()) statusPoll.start();
#ifdef JRC_WORKBENCH_VERIFICATION
        if(qEnvironmentVariableIsSet("JRC_WORKBENCH_VERIFY_DIR")&&!qEnvironmentVariableIsSet("JRC_WORKBENCH_VERIFY_REAL_HELPER")) {
            values={{"ok",true},{"loggedIn",!qEnvironmentVariableIsSet("JRC_WORKBENCH_VERIFY_ACCOUNT") && !qEnvironmentVariableIsSet("JRC_WORKBENCH_VERIFY_ENTRY")},
                    {"network",QStringLiteral("合成网络状态")}};
            if (qEnvironmentVariableIsSet("JRC_WORKBENCH_VERIFY_V3"))
                values.insert("update",QVariantMap{{"current","2026.01.01"},{"version","2026.01.02"},
                    {"digest","fixture"},{"message",QStringLiteral("已验证发布签名 · 112 MB")}});
            if (qEnvironmentVariableIsSet("JRC_WORKBENCH_VERIFY_LOOPBACK")) {
                QFile host(QDir(qEnvironmentVariable("JRC_WORKBENCH_VERIFY_DIR")).filePath("host.sha256"));
                if (!host.open(QIODevice::ReadOnly)) return;
                values.insert("accountDevices",QVariantList{QVariantMap{{"id","fixture"},{"name","Isolated loopback"},
                    {"address","127.0.0.1"},{"port",54989},{"certificate",QString::fromLatin1(host.read(64))},{"online",true}}});
            }
            emit stateChanged(); emit changed();return;
        }
#endif
        const QDir client(QCoreApplication::applicationDirPath());
        QString program = QDir::cleanPath(client.absoluteFilePath("../giantsRemote.exe"));
        if (!QFileInfo(program).isFile()) program = QDir::cleanPath(client.absoluteFilePath("../giantsRemote/giantsRemote.exe"));
#ifdef JRC_WORKBENCH_VERIFICATION
        // Only verification builds with an isolated profile exercise a real create-process failure.
        if (qEnvironmentVariableIsSet("JRC_WORKBENCH_VERIFY_DIR") &&
            qEnvironmentVariableIsSet("JRC_WORKBENCH_VERIFY_REAL_HELPER") && !verificationStarts++)
            program = client.absoluteFilePath("fixture-missing-once.exe");
#endif
        process.setProgram(program);
        process.setArguments({QStringLiteral("--workbench-local-access")});
        process.setWorkingDirectory(QFileInfo(program).absolutePath());
        waiting = true;
        inFlight = QStringLiteral("initialize"); updateBusy();
        buffer.clear();
        // FailedToStart may be emitted synchronously on Windows.
        replyDeadline.start(45000);
        process.start();
    }

    Q_INVOKABLE bool restartAfterUpdate() {
#ifdef JRC_WORKBENCH_VERIFICATION
        if (qEnvironmentVariableIsSet("JRC_WORKBENCH_VERIFY_V3")) {
            ++verificationRestarts;
            return true;
        }
#endif
        if (shuttingDown || !values.value("update").toMap().value("installed").toBool()
            || qEnvironmentVariableIntValue("JRC_WORKBENCH_SUPERVISED") != 1
            || !qEnvironmentVariableIsEmpty("JRC_WORKBENCH_SESSION_KEY")) return false;
        // The supervisor verifies the signed receipt and executable again after
        // the owned helper and single-instance tray window have shut down.
        QCoreApplication::exit(0x4a53);
        return true;
    }

    Q_INVOKABLE bool request(QVariantMap arguments) {
#ifdef JRC_WORKBENCH_VERIFICATION
        if(qEnvironmentVariableIsSet("JRC_WORKBENCH_VERIFY_DIR")&&!qEnvironmentVariableIsSet("JRC_WORKBENCH_VERIFY_REAL_HELPER")) {
            const auto command=arguments.value("command").toString();
            if (command == QStringLiteral("status")) ++verificationPolls;
            if (command == QStringLiteral("install-update") && arguments.value("digest")=="fixture") {
                ++verificationUpdates;
                values.insert("update",QVariantMap{{"busy",true},{"percent",1}});
            }
            if (command == QStringLiteral("pair-peer") && qEnvironmentVariableIsSet("JRC_WORKBENCH_VERIFY_LOOPBACK")) {
                const auto peer = values.value("accountDevices").toList().first().toMap();
                if (arguments.value("address").toString()!="127.0.0.1" || peer.value("port").toInt()!=54989) return false;
                const auto pin = arguments.value("pin").toString();
                QSaveFile intent(QDir(qEnvironmentVariable("JRC_WORKBENCH_VERIFY_DIR")).filePath("pair.test"));
                if (!intent.open(QIODevice::WriteOnly)) return false;
                intent.write(QCryptographicHash::hash(IdentityManager::get()->getCertificate(),QCryptographicHash::Sha256).toHex());
                intent.write(pin.toLatin1());
                if (!intent.commit()) return false;
                values.insert("readyPair",QVariantMap{{"address","127.0.0.1"},{"pin",pin},{"serverCertificate",peer.value("certificate")}});
            } else if (command == QStringLiteral("pair-consumed")) values.remove("readyPair");
            else if(command==QStringLiteral("login")) {
                values.insert("loggedIn",true);values.insert("username",arguments.value("username"));
                values.insert("accountDevices",QVariantList{QVariantMap{{"id",QStringLiteral("33333333-3333-4333-8333-333333333333")},
                    {"name",QStringLiteral("工作室电脑")},{"address",QStringLiteral("100.64.0.23")},{"port",47989},{"online",false}}});
            } else if(command==QStringLiteral("account-remove")) {
                values.insert("accountDevices",QVariantList{});
            } else if(command==QStringLiteral("logout")) values.insert("loggedIn",false);
            if(command!=QStringLiteral("status")) { emit stateChanged(); emit changed(); }
            return true;
        }
#endif
        if (process.state() != QProcess::Running) return false;
        if (waiting) {
            if (inFlight != QStringLiteral("status") || !pending.isEmpty() || arguments.value("command") == QStringLiteral("status")) return false;
            pending = arguments; updateBusy(); return true;
        }
        return send(arguments);
    }
#ifdef JRC_WORKBENCH_VERIFICATION
    void verificationReadiness(bool online, bool verified, bool host = true) {
        values.insert("online",online);
        values.insert("outgoing",true);
        values.insert("fileReady",online);
        values.insert("message",online?QString():QStringLiteral("请先退出另一个工作台。"));
        auto rows=values.value("accountDevices").toList();
        auto peer=rows.first().toMap();
        peer.insert("online",verified);
        peer.insert("host",host);
        peer.insert("files",host);
        rows[0]=peer;
        values.insert("accountDevices",rows);
        emit stateChanged(); emit changed();
    }
    int verificationUpdates = 0;
    int verificationRestarts = 0;
    void verificationUpdateState(bool installed, bool stream) {
        values.insert("update",installed ? QVariantMap{{"installed",true},{"percent",100}}
                : QVariantMap{{"digest","fixture"},{"version","2026.01.02"},{"local",true}});
        values.insert("receivingStream",stream);
        emit stateChanged(); emit changed();
    }
    int verificationPolls = 0;
    int verificationStarts = 0;
    qint64 verificationProcessId() const {return process.processId();}
    void verificationCrashHelper() {process.kill();}
#endif

signals:
    void stateChanged();
    void transferChanged();
    void transferBrowser(const QVariantMap& page);
    void busyChanged();
    void changed();

private:
    bool send(QVariantMap arguments) {
        // Bind file browsing to the same client identity we use for pairing.
        const auto fingerprint = QCryptographicHash::hash(IdentityManager::get()->getCertificate(), QCryptographicHash::Sha256).toHex();
        arguments.insert("controlClient", QString::fromLatin1(fingerprint));
        if (arguments.value("command") == QStringLiteral("pair-peer"))
            arguments.insert("certificate", QString::fromLatin1(fingerprint));
        if (refreshNetwork && arguments.value("command") == QStringLiteral("status")) {
            arguments.insert("refreshNetwork", true);
            refreshNetwork = false;
        }
        auto data = QJsonDocument(QJsonObject::fromVariantMap(arguments)).toJson(QJsonDocument::Compact);
        data.append('\n');
        if (data.size() > 16384 || process.write(data) != data.size()) return false;
        waiting = true;
        inFlight = arguments.value("command").toString();
        replyDeadline.start(inFlight == "status" ? 20000 : 45000);
        if (inFlight == "logout") transfers.setEnabled(false);
        updateBusy();
        return true;
    }
    void updateBusy() {
        const bool next = !pending.isEmpty() || (waiting && inFlight != QStringLiteral("status"));
        if (next != interactiveBusy) { interactiveBusy = next; emit busyChanged(); }
    }
    void scheduleRestart(const QString& reason, int limit) {
        if (shuttingDown || retryTimer.isActive()) return;
        statusPoll.stop();
        replyDeadline.stop();
        healthy.invalidate();
        // Never replay an interrupted login, clipboard or file operation.
        const bool retry = limit < 0 || failures < limit;
        const int delay = qMin(30, 1 << qMin(failures, 5));
        if (failures < 30) ++failures;
        values.insert("helperUnavailable", true);
        values.insert("ok", false);
        values.remove("readyPair");
        if (retry) retryTimer.start(delay * 1000);
        fail(reason + (retry ? QStringLiteral(" %1 秒后自动重试。").arg(delay)
                             : QStringLiteral(" 你可以手动重试。")));
    }
    void fail(const QString& message) {
        waiting = false;
        transfers.setEnabled(false);
        inFlight.clear(); pending.clear(); updateBusy();
        values.insert(QStringLiteral("running"),false);
        values.insert(QStringLiteral("online"),false);
        values.insert(QStringLiteral("outgoing"),false);
        values.insert(QStringLiteral("fileReady"),false);
        fileProof.update({});
        values.remove(QStringLiteral("starting"));
        values.insert(QStringLiteral("message"),message);
        emit stateChanged(); emit changed();
    }
    FileControlProof fileProof;
    QTimer retryTimer;
    QElapsedTimer healthy;
    bool refreshNetwork = false;
    QTimer statusPoll;
    QTimer replyDeadline;
    QProcess process;
    TransferBridge transfers;
    QByteArray buffer;
    QVariantMap values;
    QString inFlight;
    QVariantMap pending;
    bool interactiveBusy = false;
    bool waiting = false;
    bool shuttingDown=false;
    int failures=0;
};
