#pragma once

#include "WorkbenchChannel.hpp"
#include "FrameSource.hpp"
#include "StreamPolicy.hpp"
#include <QObject>
#include <QCoreApplication>
#include <QDir>
#include <QProcess>
#include <QProcessEnvironment>
#include <QTimer>
#include <QWindow>
#ifdef Q_OS_WIN
#include <QQuickWindow>
#include <QSGRendererInterface>
#endif
#include <QVariantMap>

class RemoteSession : public QObject {
    Q_OBJECT
    Q_PROPERTY(bool automatic MEMBER automatic NOTIFY automaticChanged)
    Q_PROPERTY(bool running READ running NOTIFY changed)
    Q_PROPERTY(QString activeScreen READ activeScreen NOTIFY changed)
    Q_PROPERTY(QString desiredScreen READ desiredScreen WRITE setDesiredScreen NOTIFY desiredScreenChanged)
    Q_PROPERTY(bool protectScreen READ protectScreen WRITE setProtectScreen NOTIFY protectionChanged)
    Q_PROPERTY(bool screenLocked READ screenLocked NOTIFY protectionChanged)
    Q_PROPERTY(bool connected READ connected NOTIFY changed)
    Q_PROPERTY(bool mayControl READ mayControl NOTIFY changed)
    Q_PROPERTY(bool controlMode READ controlMode NOTIFY changed)
    Q_PROPERTY(bool requestedControl READ requestedControl NOTIFY changed)
    Q_PROPERTY(bool liveBitrateSupported READ liveBitrateSupported NOTIFY changed)
    Q_PROPERTY(int liveBitrateLimit READ liveBitrateLimit NOTIFY changed)
    Q_PROPERTY(int liveBitrateMinimum READ liveBitrateMinimum NOTIFY changed)
    Q_PROPERTY(bool minimized READ minimized NOTIFY minimizedChanged)
    Q_PROPERTY(QWindow* viewerWindow READ viewerWindow NOTIFY viewerWindowChanged)
    Q_PROPERTY(QVariantMap metrics READ metrics NOTIFY metricsChanged)
    Q_PROPERTY(FrameSource* frames READ frames CONSTANT)
public:
    explicit RemoteSession(QObject* parent = nullptr) : QObject(parent) {
        routeTimer.setSingleShot(true);
        privacyGuard.setSingleShot(true);
        connect(&routeTimer, &QTimer::timeout, this, [this]{
            if (!shouldSwitch()) return;
            routeChoice = preferredScreen;
            restart();
        });
        connect(&privacyGuard, &QTimer::timeout, this, [this]{
            emit protectionChanged();
            scheduleRoute();
        });
        poll.setInterval(100);
        connect(&poll, &QTimer::timeout, this, [this] {
            frameSource.updateSpecification(channel.frameSpecification(),channel.frameRate());
            const auto next = channel.read();
            if (next.phase != state.phase || next.control != state.control || next.minimized != state.minimized) {
                const bool first = state.phase != 1 && next.phase == 1;
                state = next;
                if (!state.control) watchPending = false;
                emit changed();
                emit minimizedChanged();
                if (first) {
                    emit connectionStarted();
                    scheduleRoute();
                }
            } else state = next;
            observeRate();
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
    QString activeScreen() { return connected() ? channel.activeScreen() : QString(); }
    QString desiredScreen()const { return preferredScreen; }
    bool protectScreen()const { return privacyProtected; }
    bool screenLocked()const { return privacyProtected || privacyGuard.isActive(); }
    void setProtectScreen(bool value) {
        if (privacyProtected == value) return;
        privacyProtected = value;
        emit protectionChanged();
        scheduleRoute();
    }
    void setDesiredScreen(const QString& key) {
        if (preferredScreen == key) return;
        preferredScreen = key;
        emit desiredScreenChanged();
        scheduleRoute();
    }
    bool running() const { return process.state() != QProcess::NotRunning; }
    bool connected() const { return running() && state.phase == 1; }
    bool mayControl() const { return connected() && !stopping && !watchPending && controlMode(); }
    bool controlMode() const { return state.control != 0; }
    bool requestedControl() const { return controlMode() && !watchPending; }
    bool liveBitrateSupported() { return liveBitrateLimit() > 0; }
    int liveBitrateLimit() { return connected() ? channel.rateLimit() : 0; }
    int liveBitrateMinimum() { return StreamPolicy::LiveRate::minimum(liveBitrateLimit()); }
    bool minimized() const { return containerMinimized; }
    QWindow* viewerWindow() const { return foreign; }
    FrameSource* frames(){return &frameSource;}
    void sendInput(quint32 type,qint32 a=0,qint32 b=0,qint32 c=0,qint32 d=0){
        if(mayControl() || (type == WorkbenchChannel::ReleaseInput && connected())){
            channel.input({type,a,b,c,d});
#ifdef JRC_WORKBENCH_VERIFICATION
            emit verificationInput(type,a,b,c,d);
#endif
        }
    }
    QVariantMap metrics() {
        return {{QStringLiteral("latency"),channel.rtt()},{QStringLiteral("jitter"),channel.jitter()},
                {QStringLiteral("adaptive"),channel.adaptive()},{QStringLiteral("loss"),channel.lossPercent()},
                {QStringLiteral("ratePermille"),channel.ratePermille()},
                {QStringLiteral("recovered"),channel.recovered()},{QStringLiteral("congested"),channel.congested()},
                {QStringLiteral("packets"),channel.packets()},{QStringLiteral("lost"),channel.lost()}};
    }
    Q_INVOKABLE void setContainerMinimized(bool value) {
        if (containerMinimized == value) return;
        containerMinimized = value;
        emit minimizedChanged();
    }
    Q_INVOKABLE void discardRateHistory() {
        retryRate.clear();
        trackRate = false;
    }
    Q_INVOKABLE bool start(const QString& deviceId, bool control, bool recovery = false) {
        if (running() || restartQueued) return false;
        routeChoice.clear();
        fullFallback = false;
        privacyGuard.stop();
        emit protectionChanged();
        return launch(deviceId,control,recovery);
    }
private:
    bool shouldSwitch() {
        if (!connected() || stopping || fullFallback || screenLocked() || preferredScreen.isEmpty()) return false;
        const auto current = activeScreen();
        if (preferredScreen == QStringLiteral("all")) return !current.isEmpty();
        return channel.canSelectScreen() && preferredScreen != current;
    }
    void scheduleRoute() {
        routeTimer.stop();
        if (!shouldSwitch()) return;
        // Coalesce tab drags. Wait before reducing an atlas after a merge, so
        // quickly detaching the same tab does not churn the transport.
        routeTimer.start(activeScreen().isEmpty() ? 1500 : 175);
    }
    void observeRate() {
        if (!trackRate || !automatic || stopping || !state.rendered) return;
        const auto packets = channel.packets();
        const int sent = channel.sentAdaptiveRate();
        if (!packets || (packets == observedPackets && sent == observedRate)) return;
        // A late rate command may follow the last received video packet.
        // Reusing its timestamp avoids extending the retry window on a stall.
        if (packets != observedPackets) {
            observedPackets = packets;
            lastTrafficAt = StreamPolicy::RetryRate::now();
        }
        observedRate = sent;
        retryRate.observe(lastDevice,channel.rateLimit(),sent,lastTrafficAt);
    }
    bool launch(const QString& deviceId, bool control, bool recovery = false) {
        if (running() || deviceId.isEmpty() || deviceId.startsWith('-') || deviceId.size() > 128) return false;
        channel.detach();
        if (!channel.create(control)) return false;
#ifdef Q_OS_WIN
        channel.allowTextures(QQuickWindow::graphicsApi()==QSGRendererInterface::Direct3D11 &&
                              !qEnvironmentVariableIsSet("GIANTSREMOTE_CPU_FRAMES"));
#endif
        state = channel.read();
        frameSource.bind(channel.key());
        stopping = false;
        watchPending = false;
        finished = false;
        lastDevice = deviceId;
        trackRate = automatic;
        observedPackets = 0;
        observedRate = 0;
        auto environment = QProcessEnvironment::systemEnvironment();
        environment.insert(QStringLiteral("JRC_WORKBENCH_SESSION_KEY"),channel.key());
        environment.insert(QStringLiteral("JRC_WORKBENCH_SCREEN"),routeChoice);
        environment.insert(QStringLiteral("JRC_WORKBENCH_SHARED_FRAMES"),QStringLiteral("1"));
        environment.insert(QStringLiteral("JRC_WORKBENCH_CONTROL"),control ? QStringLiteral("1") : QStringLiteral("0"));
        environment.insert(QStringLiteral("JRC_WORKBENCH_ADAPTIVE"),automatic ? QStringLiteral("1") : QStringLiteral("0"));
        environment.insert(QStringLiteral("JRC_WORKBENCH_RETRY_RATE"),
                           retryRate.forLaunch(deviceId,recovery,automatic,StreamPolicy::RetryRate::now()));
        environment.insert(QStringLiteral("JRC_WORKBENCH_OWNER_PID"),QString::number(QCoreApplication::applicationPid()));
        process.setProcessEnvironment(environment);
        process.setProgram(QCoreApplication::applicationFilePath());
        process.setArguments({QStringLiteral("stream"),deviceId,QStringLiteral("Desktop")});
        process.setWorkingDirectory(QDir::currentPath());
        process.start();
        emit changed();
        return true;
    }
public:
    Q_INVOKABLE bool setControl(bool control) {
        if (!connected() || stopping || !channel.send(control ? WorkbenchChannel::Control : WorkbenchChannel::Watch)) return false;
        // A revoke takes effect locally before the worker acknowledges it.
        watchPending = !control;
        emit changed();
        return true;
    }
    Q_INVOKABLE void observeVideo(int fps, int budgetKbps) {
        if (!connected()) return;
        if (fps >= 24 && fps <= 240 && channel.frameRate() != fps) channel.setFrameRate(fps);
        if (budgetKbps >= 2000 && budgetKbps <= 100000 && liveBitrateSupported() && channel.rateLimit() != budgetKbps) {
            if (!StreamPolicy::RetryRate::similarBudget(channel.rateLimit(),budgetKbps)) discardRateHistory();
            channel.setRateLimit(budgetKbps);
            emit changed();
        }
    }
    Q_INVOKABLE bool setLiveBitrate(int kbps, bool enableAutomatic) {
        if (stopping || !channel.requestRate(StreamPolicy::LiveRate::request(liveBitrateLimit(), kbps, enableAutomatic)))
            return false;
        if (!enableAutomatic) discardRateHistory();
        return true;
    }
    Q_INVOKABLE bool requestPrivacy(bool enabled) {
        if (!mayControl() || !channel.send(enabled ? WorkbenchChannel::PrivacyOn : WorkbenchChannel::PrivacyOff)) return false;
        // Route renegotiation ends the current privacy lease. Suspend it while
        // waiting for a trustworthy status from the host, also on slow links.
        privacyGuard.start(6500);
        routeTimer.stop();
        emit protectionChanged();
#ifdef JRC_WORKBENCH_VERIFICATION
        emit verificationPrivacyRequest(enabled);
#endif
        return true;
    }
    Q_INVOKABLE void restart() {
        if (!connected()) return;
        if (stopping) return;
        routeTimer.stop();
        if (routeChoice.isEmpty()) routeChoice = activeScreen();
        resumeControl = requestedControl();
        restarting = true;
        requestStop();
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
        discardRateHistory();
        routeTimer.stop();
        restarting = false;
        ++restartGeneration;
        if (restartQueued) {
            restartQueued = false;
            emit sessionEnded(false, false, false, {});
            return;
        }
        requestStop();
    }
private:
    void requestStop() {
        if (!running() || stopping) return;
        stopping = true;
        emit changed();
        channel.send(WorkbenchChannel::Close);
        closeDeadline.start();
    }
signals:
#ifdef JRC_WORKBENCH_VERIFICATION
    void verificationPrivacyRequest(bool enabled);
    void verificationInput(quint32 type,qint32 a,qint32 b,qint32 c,qint32 d);
#endif
    void changed();
    void desiredScreenChanged();
    void protectionChanged();
    void minimizedChanged();
    void automaticChanged();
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
        const bool retryable = state.interrupted || (state.rendered && process.exitStatus() == QProcess::CrashExit);
        if (stopping || (state.rendered && !retryable)) discardRateHistory();
        else if (retryable) observeRate();
        frameSource.bind(QString());
        if (foreign) {
            auto* stale = foreign;
            foreign = nullptr;
            emit viewerWindowChanged();
            stale->deleteLater();
        }
        routeTimer.stop();
        const bool retryFull = !stopping && !state.rendered && !channel.activeScreen().isEmpty()
                            && !fullFallback && !state.interrupted;
        if (retryFull) {
            fullFallback = true;
            resumeControl = requestedControl();
            routeChoice = QStringLiteral("all");
            restarting = true;
        }
        channel.detach();
        restartQueued = restarting;
        emit changed();
        if (restarting) {
            restarting = false;
            const bool control = resumeControl;
            const int ticket=++restartGeneration;
            QTimer::singleShot(0,this,[this,control,ticket] {
                if (ticket != restartGeneration || running()) return;
                restartQueued = false;
                if (!launch(lastDevice,control)) emit sessionEnded(false,false,false,QStringLiteral("重新连接失败，请重试。"));
            });
            return;
        }
        emit sessionEnded(state.rendered, !stopping && retryable, state.displaySwitched, error);
    }
    QProcess process;
    QTimer poll, closeDeadline, routeTimer, privacyGuard;
    QString preferredScreen, routeChoice;
    bool privacyProtected = false;
    bool fullFallback = false;
    bool resumeControl = false;
    bool restartQueued = false;
    WorkbenchChannel channel;
    WorkbenchChannel::State state;
    bool stopping = false;
    bool watchPending = false;
    bool finished = true;
    bool containerMinimized = false;
    QWindow* foreign = nullptr;
    QString lastDevice;
    StreamPolicy::RetryRate retryRate;
    quint32 observedPackets = 0;
    qint64 lastTrafficAt = 0;
    int observedRate = 0;
    bool trackRate = false;
    bool automatic = false;
    bool restarting = false;
    int restartGeneration = 0;
    FrameSource frameSource{this};
};
