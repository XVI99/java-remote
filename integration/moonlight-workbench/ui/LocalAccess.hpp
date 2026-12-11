#pragma once

#include <QObject>
#include <QProcess>
#include <QVariantMap>
#include <QDir>
#include <QFileInfo>
#include <QCoreApplication>
#include <QJsonDocument>
#include <QJsonObject>
#include <QCryptographicHash>
#include <QTimer>
#include "backend/identitymanager.h"

class LocalAccess : public QObject {
    Q_OBJECT
    Q_PROPERTY(QVariantMap state READ state NOTIFY stateChanged)
    Q_PROPERTY(bool busy READ busy NOTIFY busyChanged)
public:
    explicit LocalAccess(QObject* parent = nullptr) : QObject(parent) {
        connect(&process, &QProcess::readyReadStandardOutput, this, [this] {
            buffer += process.readAllStandardOutput();
            if (buffer.size() > 131072) {
                process.kill();
                fail(QStringLiteral("本机访问组件返回异常。"));
                return;
            }
            while (buffer.contains('\n')) {
                const auto newline = buffer.indexOf('\n');
                const auto line = buffer.left(newline);
                buffer.remove(0,newline+1);
                QJsonParseError error;
                const auto response = QJsonDocument::fromJson(line,&error);
                if (error.error != QJsonParseError::NoError || !response.isObject()) {
                    process.kill();
                    fail(QStringLiteral("无法读取本机访问状态。"));
                    return;
                }
                const auto command = inFlight;
                inFlight.clear();
                waiting = false;
                failures=0;
                const auto updated = response.object().toVariantMap();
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
            if (error == QProcess::FailedToStart) fail(QStringLiteral("本机访问组件缺失，请使用完整应用包。"));
        });
        connect(&process, qOverload<int,QProcess::ExitStatus>(&QProcess::finished), this, [this] {
            waiting = false;
            inFlight.clear(); pending.clear(); updateBusy();
            values.insert(QStringLiteral("running"),false);
            values.insert(QStringLiteral("online"),false);
            values.insert(QStringLiteral("message"),QStringLiteral("本机访问已停止"));
            emit stateChanged(); emit changed();
            if(!shuttingDown && QFileInfo(process.program()).isFile()) {
                const int delay=qMin(30000,1000 << qMin(failures++,5));
                QTimer::singleShot(delay,this,[this] { if(!shuttingDown)initialize(); });
            }
        });
    }

    ~LocalAccess() override {
        shuttingDown=true;
        process.closeWriteChannel();
        if (process.state() != QProcess::NotRunning && !process.waitForFinished(1200)) {
            process.kill();
            process.waitForFinished(1000);
        }
    }

    QVariantMap state() const { return values; }
    bool busy() const { return interactiveBusy; }

    Q_INVOKABLE void initialize() {
#ifdef JRC_WORKBENCH_VERIFICATION
        if(qEnvironmentVariableIsSet("JRC_WORKBENCH_VERIFY_DIR")&&!qEnvironmentVariableIsSet("JRC_WORKBENCH_VERIFY_REAL_HELPER")) {
            values={{"ok",true},{"loggedIn",!qEnvironmentVariableIsSet("JRC_WORKBENCH_VERIFY_ACCOUNT")},
                    {"network",QStringLiteral("合成网络状态")}};
            emit stateChanged(); emit changed();return;
        }
#endif
        if (process.state() != QProcess::NotRunning) return;
        const QDir client(QCoreApplication::applicationDirPath());
        QString program = QDir::cleanPath(client.absoluteFilePath("../JavaRemote.exe"));
        if (!QFileInfo(program).isFile()) program = QDir::cleanPath(client.absoluteFilePath("../JavaRemote/JavaRemote.exe"));
        process.setProgram(program);
        process.setArguments({QStringLiteral("--workbench-local-access")});
        process.setWorkingDirectory(QFileInfo(program).absolutePath());
        waiting = true;
        inFlight = QStringLiteral("initialize"); updateBusy();
        buffer.clear();
        process.start();
    }

    Q_INVOKABLE bool request(QVariantMap arguments) {
#ifdef JRC_WORKBENCH_VERIFICATION
        if(qEnvironmentVariableIsSet("JRC_WORKBENCH_VERIFY_DIR")&&!qEnvironmentVariableIsSet("JRC_WORKBENCH_VERIFY_REAL_HELPER")) {
            const auto command=arguments.value("command").toString();
            if(command==QStringLiteral("login")) {
                values.insert("loggedIn",true);values.insert("username",arguments.value("username"));
                values.insert("accountDevices",QVariantList{QVariantMap{{"id",QStringLiteral("33333333-3333-4333-8333-333333333333")},
                    {"name",QStringLiteral("合成离线设备")},{"address",QStringLiteral("100.64.0.23")},{"port",47989},{"online",false}}});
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
    qint64 verificationProcessId() const {return process.processId();}
    void verificationCrashHelper() {process.kill();}
#endif

signals:
    void stateChanged();
    void busyChanged();
    void changed();

private:
    bool send(QVariantMap arguments) {
        if(arguments.value("command")==QStringLiteral("pair-peer"))
            arguments.insert("certificate",QString::fromLatin1(QCryptographicHash::hash(IdentityManager::get()->getCertificate(),QCryptographicHash::Sha256).toHex()));
        auto data = QJsonDocument(QJsonObject::fromVariantMap(arguments)).toJson(QJsonDocument::Compact);
        data.append('\n');
        if (data.size() > 16384 || process.write(data) != data.size()) return false;
        waiting = true;
        inFlight = arguments.value("command").toString();
        updateBusy();
        return true;
    }
    void updateBusy() {
        const bool next = !pending.isEmpty() || (waiting && inFlight != QStringLiteral("status"));
        if (next != interactiveBusy) { interactiveBusy = next; emit busyChanged(); }
    }
    void fail(const QString& message) {
        waiting = false;
        inFlight.clear(); pending.clear(); updateBusy();
        values.insert(QStringLiteral("running"),false);
        values.insert(QStringLiteral("online"),false);
        values.insert(QStringLiteral("message"),message);
        emit stateChanged(); emit changed();
    }
    QProcess process;
    QByteArray buffer;
    QVariantMap values;
    QString inFlight;
    QVariantMap pending;
    bool interactiveBusy = false;
    bool waiting = false;
    bool shuttingDown=false;
    int failures=0;
};
