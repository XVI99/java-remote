#pragma once

#include "WorkbenchChannel.hpp"
#include "FrameSource.hpp"
#include <QObject>
#include <QCoreApplication>
#include <QDir>
#include <QProcess>
#include <QProcessEnvironment>
#include <QTimer>
#include <QWindow>
#include <QVariantMap>

class RemoteSession : public QObject {
    Q_OBJECT
    Q_PROPERTY(bool running READ running NOTIFY changed)
    Q_PROPERTY(bool connected READ connected NOTIFY changed)
    Q_PROPERTY(bool controlMode READ controlMode NOTIFY changed)
    Q_PROPERTY(bool minimized READ minimized NOTIFY minimizedChanged)
    Q_PROPERTY(QWindow* viewerWindow READ viewerWindow NOTIFY viewerWindowChanged)
    Q_PROPERTY(QVariantMap metrics READ metrics NOTIFY metricsChanged)
    Q_PROPERTY(FrameSource* frames READ frames CONSTANT)
public:
    explicit RemoteSession(QObject* parent = nullptr) : QObject(parent) {
        poll.setInterval(100);
        connect(&poll, &QTimer::timeout, this, [this] {
            frameSource.updateSpecification(channel.frameSpecification());
            const auto next = channel.read();
            if (next.phase != state.phase || next.control != state.control || next.minimized != state.minimized) {
                const bool first = state.phase != 1 && next.phase == 1;
                state = next;
                emit changed();
                emit minimizedChanged();
                if (first) emit connectionStarted();
            } else state = next;
            emit metricsChanged();
        });
        connect(&process, &QProcess::readyReadStandardOutput, this, [this] { process.readAllStandardOutput(); });
        connect(&process, &QProcess::readyReadStandardError, this, [this] { process.readAllStandardError(); });
        connect(&process, &QProcess::started, this, [this] { poll.start(); emit changed(); });
        connect(&process, &QProcess::errorOccurred, this, [this](QProcess::ProcessError error) {
            if (error == QProcess::FailedToStart) finish(QStringLiteral("无法打开远控窗口，请检查应用文件是否完整。"));
        });
        connect(&process, qOverload<int,QProcess::ExitStatus>(&QProcess::finished), this,
                [this](int code, QProcess::ExitStatus status) {
            finish(!stopping && (code != 0 || status == QProcess::CrashExit)
                   ? QStringLiteral("远控窗口未能正常运行，请确认对方在线后重新连接。") : QString());
        });
        closeDeadline.setSingleShot(true);
        closeDeadline.setInterval(5000);
        connect(&closeDeadline, &QTimer::timeout, this, [this] { if (running()) process.kill(); });
    }
    ~RemoteSession() override {
        process.disconnect(this);
        if (running()) {
            channel.send(WorkbenchChannel::Close);
            if (!process.waitForFinished(1500)) { process.kill(); process.waitForFinished(1000); }
        }
    }
    bool running() const { return process.state() != QProcess::NotRunning; }
    bool connected() const { return running() && state.phase == 1; }
    bool controlMode() const { return state.control != 0; }
    bool minimized() const { return containerMinimized; }
    QWindow* viewerWindow() const { return foreign; }
    FrameSource* frames(){return &frameSource;}
    void sendInput(quint32 type,qint32 a=0,qint32 b=0,qint32 c=0,qint32 d=0){
        if(connected()){
            channel.input({type,a,b,c,d});
#ifdef JRC_WORKBENCH_VERIFICATION
            emit verificationInput(type,a,b,c,d);
#endif
        }
    }
    QVariantMap metrics() {
        return {{QStringLiteral("latency"),channel.rtt()},{QStringLiteral("jitter"),channel.jitter()},
                {QStringLiteral("packets"),channel.packets()},{QStringLiteral("lost"),channel.lost()}};
    }
    Q_INVOKABLE void setContainerMinimized(bool value) {
        if (containerMinimized == value) return;
        containerMinimized = value;
        emit minimizedChanged();
    }
    Q_INVOKABLE bool start(const QString& deviceId, bool control) {
        if (running() || deviceId.isEmpty() || deviceId.startsWith('-') || deviceId.size() > 128) return false;
        channel.detach();
        if (!channel.create(control)) return false;
        state = channel.read();
        frameSource.bind(channel.key());
        stopping = false;
        finished = false;
        lastDevice = deviceId;
        auto environment = QProcessEnvironment::systemEnvironment();
        environment.insert(QStringLiteral("JRC_WORKBENCH_SESSION_KEY"),channel.key());
        environment.insert(QStringLiteral("JRC_WORKBENCH_SHARED_FRAMES"),QStringLiteral("1"));
        environment.insert(QStringLiteral("JRC_WORKBENCH_CONTROL"),control ? QStringLiteral("1") : QStringLiteral("0"));
        process.setProcessEnvironment(environment);
        process.setProgram(QCoreApplication::applicationFilePath());
        process.setArguments({QStringLiteral("stream"),deviceId,QStringLiteral("Desktop")});
        process.setWorkingDirectory(QDir::currentPath());
        process.start();
        emit changed();
        return true;
    }
    Q_INVOKABLE bool setControl(bool control) {
        return connected() && channel.send(control ? WorkbenchChannel::Control : WorkbenchChannel::Watch);
    }
    Q_INVOKABLE bool requestPrivacy(bool enabled) {
        return connected() && channel.send(enabled ? WorkbenchChannel::PrivacyOn : WorkbenchChannel::PrivacyOff);
    }
    Q_INVOKABLE void restart() {
        if (!connected()) return;
        restarting = true;
        stop();
    }
    Q_INVOKABLE bool showWindow() {
        if (!connected()) return false;
        emit showRequested();
        return true;
    }
    Q_INVOKABLE bool minimizeWindow() {
        if (!connected()) return false;
        emit minimizeRequested();
        return true;
    }
    Q_INVOKABLE void stop() {
        if (!running()) return;
        stopping = true;
        channel.send(WorkbenchChannel::Close);
        closeDeadline.start();
    }
signals:
#ifdef JRC_WORKBENCH_VERIFICATION
    void verificationInput(quint32 type,qint32 a,qint32 b,qint32 c,qint32 d);
#endif
    void changed();
    void minimizedChanged();
    void metricsChanged();
    void viewerWindowChanged();
    void showRequested();
    void minimizeRequested();
    void connectionStarted();
    void sessionEnded(bool rendered, bool interrupted, bool displaySwitched, QString error);
private:
    void finish(const QString& error) {
        if (finished) return;
        finished = true;
        poll.stop();
        closeDeadline.stop();
        state = channel.read();
        frameSource.bind(QString());
        if (foreign) {
            auto* stale = foreign;
            foreign = nullptr;
            emit viewerWindowChanged();
            stale->deleteLater();
        }
        channel.detach();
        emit changed();
        if (restarting) {
            restarting = false;
            const bool control = state.control;
            QTimer::singleShot(0,this,[this,control] {
                if (!start(lastDevice,control)) emit sessionEnded(false,false,false,QStringLiteral("重新连接失败，请重试。"));
            });
            return;
        }
        emit sessionEnded(state.rendered, !stopping && state.interrupted, state.displaySwitched, error);
    }
    QProcess process;
    QTimer poll, closeDeadline;
    WorkbenchChannel channel;
    WorkbenchChannel::State state;
    bool stopping = false;
    bool finished = true;
    bool containerMinimized = false;
    QWindow* foreign = nullptr;
    QString lastDevice;
    bool restarting = false;
    FrameSource frameSource{this};
};
