"""Apply the JavaRemote Qt workbench to the locked, derived Moonlight Qt source tree."""

from argparse import ArgumentParser
from pathlib import Path
import shutil
import subprocess


INTEGRATION = Path(__file__).resolve().parent
ROOT = INTEGRATION.parents[1]
SOURCE = ROOT / "tools" / "moonlight-qt-build-src"
PIN = "cd84021db2e90466214fe25859ccdaca91dafc58"
COMMON_PIN = "81cdfa05e980a706c86f153889ac557eff8be814"


def main():
    parser = ArgumentParser()
    parser.add_argument("--verify", action="store_true", help="Build the isolated workbench verification fixture")
    options = parser.parse_args()
    if SOURCE.resolve() != SOURCE:
        raise SystemExit("The workbench source directory must be the local derived checkout.")
    revision = subprocess.check_output(["git", "-C", SOURCE, "rev-parse", "HEAD"], text=True).strip()
    if revision != PIN:
        raise SystemExit("The derived Moonlight Qt source does not match the locked revision.")

    app = SOURCE / "app"
    pending = {}
    upstream = {}

    common = SOURCE / "moonlight-common-c" / "moonlight-common-c"
    common_revision = subprocess.check_output(["git", "-C", common, "rev-parse", "HEAD"], text=True).strip()
    if common_revision != COMMON_PIN:
        raise SystemExit("The derived Moonlight Common C checkout does not match the locked revision.")
    def replace_common(name, original, replacement):
        path = common / name
        before = pending.get(path)
        if before is None:
            before = subprocess.check_output(["git", "-C", common, "show", f"{COMMON_PIN}:{name}"])
            before = before.decode("utf-8").replace("\r\n", "\n")
        if before.count(original) != 1:
            raise ValueError(f"Expected one locked Common C fragment in {name}.")
        pending[path] = before.replace(original, replacement, 1)

    control_anchor = "// Called by the input stream to send a packet for Gen 5+ servers"
    replace_common("src/ControlStream.c", control_anchor, """int LiSendJavaRemotePrivacyRequest(int enabled) {
    if (!IS_SUNSHINE() || !encryptedControlStream || !(SunshineFeatureFlags & 0x40000000u)) {
        return LI_ERR_UNSUPPORTED;
    }
    const uint8_t request = enabled ? 1 : 0;
    return sendMessageAndForget(0x4a71, sizeof(request), &request, CTRL_CHANNEL_GENERIC,
                                ENET_PACKET_FLAG_RELIABLE, false) ? 0 : -1;
}

int LiSendJavaRemoteCanvasPick(uint16_t x, uint16_t y) {
    if (!IS_SUNSHINE() || !encryptedControlStream || !(SunshineFeatureFlags & 0x20000000u)) {
        return LI_ERR_UNSUPPORTED;
    }
    const uint8_t request[] = { (uint8_t)(x >> 8), (uint8_t)x, (uint8_t)(y >> 8), (uint8_t)y };
    return sendMessageAndForget(0x4a72, sizeof(request), request, CTRL_CHANNEL_GENERIC,
                                ENET_PACKET_FLAG_RELIABLE, false) ? 0 : -1;
}

""" + control_anchor)
    replace_common("src/Limelight-internal.h", "// Client feature flags for x-ml-general.featureFlags SDP attribute",
                   """// JavaRemote's negotiated display-change notification, used with authenticated control v2.
#define JRC_DISPLAY_RECONNECT_FEATURE 0x10000000u
#define JRC_DISPLAY_SWITCH_TERMINATION 0xe04a5243u

// Client feature flags for x-ml-general.featureFlags SDP attribute""")
    replace_common("src/SdpGenerator.c",
                   '        snprintf(payloadStr, sizeof(payloadStr), "%" PRIu32, moonlightFeatureFlags);',
                   """        if ((SunshineFeatureFlags & JRC_DISPLAY_RECONNECT_FEATURE) &&
                (EncryptionFeaturesSupported & SS_ENC_CONTROL_V2)) {
            moonlightFeatureFlags |= JRC_DISPLAY_RECONNECT_FEATURE;
        }
        snprintf(payloadStr, sizeof(payloadStr), "%" PRIu32, moonlightFeatureFlags);""")
    replace_common("src/ControlStream.c", "                    switch (terminationErrorCode) {",
                   """                    switch (terminationErrorCode) {
                    case JRC_DISPLAY_SWITCH_TERMINATION:
                        if (!IS_SUNSHINE() || !encryptedControlStream ||
                                !(EncryptionFeaturesEnabled & SS_ENC_CONTROL_V2) ||
                                !(SunshineFeatureFlags & JRC_DISPLAY_RECONNECT_FEATURE)) {
                            terminationErrorCode = ML_ERROR_UNEXPECTED_EARLY_TERMINATION;
                        }
                        break;""")

    def content(name):
        path = app / name
        if path in pending:
            return pending[path]
        if name not in upstream:
            upstream[name] = subprocess.check_output(
                ["git", "-C", SOURCE, "show", f"{PIN}:app/{name}"]
            ).decode("utf-8").replace("\r\n", "\n")
        return upstream[name]

    def replace(name, original, replacement):
        path = app / name
        before = content(name)
        if replacement and replacement in before:
            return
        if not replacement and original not in before:
            return
        if before.count(original) != 1:
            raise ValueError(f"Expected one locked source fragment in {name}.")
        pending[path] = before.replace(original, replacement, 1)

    replace("app.pro", "    TARGET = Moonlight", "    TARGET = JavaRemoteClient")
    replace("app.pro", "    resources.qrc \\", "    workbench/workbench.qrc \\\n    resources.qrc \\")
    pending[app / "app.pro"] = content("app.pro") + "\nHEADERS += workbench/LocalAccess.hpp\n"
    replace("main.cpp", "#include <QQmlApplicationEngine>", '#include "workbench/LocalAccess.hpp"\n#include <QQmlApplicationEngine>')
    replace("main.cpp", '    qmlRegisterType<ComputerModel>("ComputerModel", 1, 0, "ComputerModel");',
            '    qmlRegisterType<LocalAccess>("JavaRemoteLocal", 1, 0, "LocalAccess");\n    qmlRegisterType<ComputerModel>("ComputerModel", 1, 0, "ComputerModel");')
    replace("main.cpp", 'setOrganizationName("Moonlight Game Streaming Project")', 'setOrganizationName("JavaRemote")')
    replace("main.cpp", 'setOrganizationDomain("moonlight-stream.com")', 'setOrganizationDomain("javaremote.local")')
    replace("main.cpp", 'setApplicationName("Moonlight")', 'setApplicationName("JavaRemoteClient")')
    replace("main.cpp", 'initialView = "qrc:/gui/PcView.qml";', 'initialView = "qrc:/jrc/Workbench.qml";')
    replace("settings/streamingpreferences.cpp", """    width = settings.value(SER_WIDTH, 1920).toInt();
    height = settings.value(SER_HEIGHT, 1080).toInt();
    fps = settings.value(SER_FPS, 60).toInt();
    enableYUV444 = settings.value(SER_YUV444, false).toBool();
    bitrateKbps = settings.value(SER_BITRATE, getDefaultBitrate(width, height, fps, enableYUV444)).toInt();""",
            """    const bool hasSavedResolution = settings.contains(SER_WIDTH) || settings.contains(SER_HEIGHT);
    width = settings.value(SER_WIDTH, hasSavedResolution ? 1920 : 2560).toInt();
    height = settings.value(SER_HEIGHT, hasSavedResolution ? 1080 : 1440).toInt();
    fps = settings.value(SER_FPS, 60).toInt();
    enableYUV444 = settings.value(SER_YUV444, false).toBool();
    const int defaultBitrate = width == 2560 && height == 1440 && fps == 60 && !enableYUV444
            ? 32000 : getDefaultBitrate(width, height, fps, enableYUV444);
    bitrateKbps = settings.value(SER_BITRATE, defaultBitrate).toInt();""")
    verify_declaration = 'class QObject;\nvoid startWorkbenchProbe(QObject* root);\n'
    verify_hook = '\n        startWorkbenchProbe(engine.rootObjects().first());'
    image_started = '        if (engine.rootObjects().isEmpty())\n            return -1;'
    project_file = app / "app.pro"
    verify_source = ("\nQT += testlib\n"
                     "SOURCES += workbench/WorkbenchProbe.cpp workbench/WorkbenchInputProbe.cpp workbench/WorkbenchPrivacyProbe.cpp\n"
                     "HEADERS += workbench/WorkbenchInputProbe.hpp\n")
    if options.verify:
        replace("main.cpp", "#include <QQmlApplicationEngine>", verify_declaration + "#include <QQmlApplicationEngine>")
        replace("main.cpp", image_started, image_started + verify_hook)
        pending[project_file] = content("app.pro") + verify_source
    replace("gui/main.qml", "    width: 1280\n    height: 600", """    width: 1120
    height: 690
    minimumWidth: 720
    minimumHeight: 530
    color: Application.styleHints.colorScheme === Qt.ColorScheme.Dark ? "#152037" : "#e6eef8" """.rstrip())
    replace("gui/main.qml", "    function doEarlyInit() {", """    function doEarlyInit() {
        StreamingPreferences.enableMdns = false
        StreamingPreferences.detectNetworkBlocking = false
        StreamingPreferences.richPresence = false
        StreamingPreferences.absoluteMouseMode = true
        StreamingPreferences.windowMode = StreamingPreferences.WM_WINDOWED""")
    replace("gui/main.qml", """                Component.onCompleted: {
                    AutoUpdateChecker.onUpdateAvailable.connect(updateAvailable)
                    AutoUpdateChecker.start()
                }
""", "")
    for handler in ["onVisibleChanged", "onActiveChanged"]:
        start = f"    {handler}: {{\n"
        replace("gui/main.qml", start, start + "        if (initialView === 'qrc:/jrc/Workbench.qml') return\n")
    replace("gui/main.qml", "                    sequence: StandardKey.New\n", "                    sequences: [StandardKey.New]\n                    enabled: toolBar.visible\n")
    replace("gui/main.qml", "                    sequence: StandardKey.HelpContents\n", "                    sequences: [StandardKey.HelpContents]\n                    enabled: toolBar.visible\n")
    replace("backend/computermanager.cpp", "    // Fetch latest compatibility data asynchronously\n    m_CompatFetcher.start();\n", "")
    replace("settings/mappingmanager.cpp", """    if (s_MappingFetcher == nullptr) {
        s_MappingFetcher = new MappingFetcher();
        s_MappingFetcher->start();
    }
""", "")

    replace("gui/computermodel.h", "        DetailsRole\n", "        DetailsRole,\n        DeviceIdRole\n")
    replace("backend/nvhttp.h", "    getServerInfo(NvLogLevel logLevel, bool fastFail = false);", """    getServerInfo(NvLogLevel logLevel, bool fastFail = false);

    QString getPairedServerInfo();""")
    replace("backend/nvhttp.cpp", "#include <stdexcept>", "#include <memory>\n#include <stdexcept>")
    replace("backend/nvhttp.cpp", "void\nNvHTTP::startApp", """QString NvHTTP::getPairedServerInfo()
{
    if (m_ServerCert.isNull() || httpsPort() == 0) {
        throw GfeHttpResponseException(401, "Missing paired host identity");
    }
    std::unique_ptr<QNetworkReply> reply(openConnection(m_BaseUrlHttps, "serverinfo", nullptr,
                                                       FAST_FAIL_TIMEOUT_MS, NVLL_NONE));
    if (reply->sslConfiguration().peerCertificate() != m_ServerCert) {
        throw GfeHttpResponseException(401, "Server certificate mismatch");
    }
    constexpr qint64 maxServerInfoBytes = 64 * 1024;
    const auto body = reply->read(maxServerInfoBytes + 1);
    if (body.size() > maxServerInfoBytes) {
        throw GfeHttpResponseException(400, "Server information too large");
    }
    const auto serverInfo = QString::fromUtf8(body);
    verifyResponseStatus(serverInfo);
    return serverInfo;
}

void
NvHTTP::startApp""")
    replace("gui/computermodel.h", "    Q_INVOKABLE void deleteComputer", """    Q_INVOKABLE QVariantMap workbenchDevice(const QString& id) const;
    enum WorkbenchRecoveryResult { HostUnavailable, PairingInvalid, HostReady };
    Q_ENUM(WorkbenchRecoveryResult)
    Q_INVOKABLE bool probeWorkbenchRecovery(const QString& id, int generation);

    Q_INVOKABLE void deleteComputer""")
    replace("gui/computermodel.h", "    void pairingCompleted(QVariant error);", """    void pairingCompleted(QVariant error);
    void workbenchRecoveryProbed(QString id, int generation, int result, int runningApp);""")
    replace("gui/computermodel.h", "    QVector<NvComputer*> m_Computers;", """    bool m_WorkbenchProbePending = false;
    QVector<NvComputer*> m_Computers;""")
    replace("gui/computermodel.cpp", '#include "computermodel.h"', """#include "computermodel.h"
#include "backend/nvhttp.h"

#include <utility>""")
    replace("gui/computermodel.cpp", "    case DetailsRole: {", """    case DeviceIdRole:
        return computer->uuid;
    case DetailsRole: {""")
    replace("gui/computermodel.cpp", '    names[DetailsRole] = "details";', """    names[DetailsRole] = "details";
    names[DeviceIdRole] = "deviceId";""")
    replace("gui/computermodel.cpp", "    m_Computers = m_ComputerManager->getComputers();", """    beginResetModel();
    m_Computers = m_ComputerManager->getComputers();
    endResetModel();""")
    replace("gui/computermodel.cpp", "Session* ComputerModel::createSessionForCurrentGame", """QVariantMap ComputerModel::workbenchDevice(const QString& id) const
{
    for (int row = 0; row < m_Computers.size(); ++row) {
        auto* computer = m_Computers.at(row);
        QReadLocker lock(&computer->lock);
        if (!id.isEmpty() && id != computer->uuid) {
            continue;
        }
        return {{"row", row}, {"id", computer->uuid}, {"name", computer->name},
                {"unknown", computer->state == NvComputer::CS_UNKNOWN},
                {"online", computer->state == NvComputer::CS_ONLINE},
                {"paired", computer->pairState == NvComputer::PS_PAIRED},
                {"address", computer->activeAddress.toString()}};
    }
    return id.isEmpty() ? QVariantMap{} : workbenchDevice(QString{});
}

class WorkbenchRecoveryProbe final : public QObject, public QRunnable
{
    Q_OBJECT
public:
    WorkbenchRecoveryProbe(QString id, NvAddress address, uint16_t port, QSslCertificate certificate, bool useTrueUid)
        : id(std::move(id)), address(std::move(address)), port(port),
          certificate(std::move(certificate)), useTrueUid(useTrueUid) {}

    void run() override
    {
        auto result = ComputerModel::HostUnavailable;
        int runningApp = 0;
        try {
            NvHTTP http(address, port, certificate, useTrueUid);
            const auto info = http.getPairedServerInfo();
            if (NvHTTP::getXmlString(info, "uniqueid") != id ||
                NvHTTP::getXmlString(info, "PairStatus") != "1") {
                result = ComputerModel::PairingInvalid;
            } else {
                result = ComputerModel::HostReady;
                runningApp = NvHTTP::getCurrentGame(info);
            }
        } catch (const GfeHttpResponseException& failure) {
            if (failure.getStatusCode() == 401) result = ComputerModel::PairingInvalid;
        } catch (const QtNetworkReplyException&) {
            // The host can briefly refuse connections during screen changes or recovery.
        }
        emit probeFinished(result, runningApp);
    }

signals:
    void probeFinished(int result, int runningApp);

private:
    const QString id;
    const NvAddress address;
    const uint16_t port;
    const QSslCertificate certificate;
    const bool useTrueUid;
};

bool ComputerModel::probeWorkbenchRecovery(const QString& id, int generation)
{
    if (id.isEmpty() || m_WorkbenchProbePending) {
        return false;
    }
    for (auto* computer : std::as_const(m_Computers)) {
        QReadLocker lock(&computer->lock);
        if (computer->uuid != id) {
            continue;
        }
        if (computer->activeAddress.isNull() || !computer->activeHttpsPort || computer->serverCert.isNull()) {
            return false;
        }
        // Keep no pointer to a device which may disappear while a request is in flight.
        auto* task = new WorkbenchRecoveryProbe(id, computer->activeAddress, computer->activeHttpsPort,
                                                computer->serverCert, !computer->isNvidiaServerSoftware);
        m_WorkbenchProbePending = true;
        connect(task, &WorkbenchRecoveryProbe::probeFinished, this,
            [this, id, generation](int result, int runningApp) {
                m_WorkbenchProbePending = false;
                emit workbenchRecoveryProbed(id, generation, result, runningApp);
            }, Qt::QueuedConnection);
        QThreadPool::globalInstance()->start(task);
        return true;
    }
    return false;
}

Session* ComputerModel::createSessionForCurrentGame""")
    replace("gui/appmodel.h", "    Q_INVOKABLE int getDirectLaunchAppIndex();", """    Q_INVOKABLE int getDirectLaunchAppIndex();

    Q_INVOKABLE int workbenchDesktopIndex() const;""")
    replace("gui/appmodel.cpp", "int AppModel::getDirectLaunchAppIndex()", """int AppModel::workbenchDesktopIndex() const
{
    for (int row = 0; row < m_VisibleApps.size(); ++row) {
        if (m_VisibleApps.at(row).name.compare(QStringLiteral("Desktop"), Qt::CaseInsensitive) == 0) {
            return row;
        }
    }
    return -1;
}

int AppModel::getDirectLaunchAppIndex()""")

    replace("streaming/session.h", "#include <QMap>", "#include <atomic>\n#include <chrono>\n#include <QMap>")
    replace("streaming/session.h", "    Q_INVOKABLE void interrupt();", """    Q_INVOKABLE void interrupt();
    Q_PROPERTY(bool workbenchMode MEMBER m_WorkbenchMode)
    Q_PROPERTY(int workbenchRunningApp MEMBER m_WorkbenchRunningApp)
    Q_INVOKABLE bool workbenchNetworkInterrupted() const { return m_WorkbenchNetworkInterrupted.load(); }
    Q_INVOKABLE bool workbenchHostDisplaySwitched() const { return m_WorkbenchHostDisplaySwitched.load(); }
    void workbenchFrameRendered();""")
    replace("streaming/session.cpp", """    Q_ASSERT(m_Computer->currentGameId == 0 ||
             m_Computer->currentGameId == m_App.id);""", """    const int runningApp = m_WorkbenchRunningApp >= 0 ? m_WorkbenchRunningApp : m_Computer->currentGameId;
    if (m_WorkbenchRunningApp >= 0 && runningApp != 0 && runningApp != m_App.id) {
        emit displayLaunchError(tr("The host is running another app"));
        return false;
    }
    Q_ASSERT(runningApp == 0 || runningApp == m_App.id);""")
    replace("streaming/session.cpp", 'http.startApp(m_Computer->currentGameId != 0 ? "resume" : "launch",',
            'http.startApp(runningApp != 0 ? "resume" : "launch",')
    replace("streaming/session.h", "    void workbenchFrameRendered();", """    Q_INVOKABLE bool workbenchHasRenderedVideo() const { return m_WorkbenchMediaRendered.load(); }
    void workbenchFrameRendered();""")
    replace("streaming/session.cpp", '#include "session.h"', """#include "session.h"
extern "C" int LiSendJavaRemotePrivacyRequest(int enabled);
extern "C" int LiSendJavaRemoteCanvasPick(uint16_t x, uint16_t y);
#ifdef JRC_WORKBENCH_VERIFICATION
#include "workbench/WorkbenchInputProbe.hpp"
#endif""")
    if options.verify:
        replace("streaming/session.cpp", '#include "session.h"',
                '#define JRC_WORKBENCH_VERIFICATION\n#include "session.h"')
    replace("streaming/session.h", "    bool m_UnexpectedTermination;", """    bool m_UnexpectedTermination;
    bool m_WorkbenchMode = false;
    int m_WorkbenchRunningApp = -1;
    std::atomic_bool m_WorkbenchMediaRendered{false};
    std::atomic_bool m_WorkbenchNetworkInterrupted{false};
    std::atomic_bool m_WorkbenchHostDisplaySwitched{false};
    std::atomic<std::chrono::steady_clock::time_point> m_WorkbenchCanvasPickReconnectUntil{};""")
    replace("streaming/session.cpp", """void Session::clConnectionTerminated(int errorCode)
{
    unsigned int portFlags = LiGetPortFlagsFromTerminationErrorCode(errorCode);""", """void Session::workbenchFrameRendered()
{
    if (!m_WorkbenchMediaRendered.load() && !m_WorkbenchMediaRendered.exchange(true)) {
        SDL_LogInfo(SDL_LOG_CATEGORY_APPLICATION, "JavaRemote first video frame reached the renderer");
    }
}

void Session::clConnectionTerminated(int errorCode)
{
    const bool networkError = errorCode == -1 || errorCode == ML_ERROR_NO_VIDEO_TRAFFIC ||
            errorCode == ML_ERROR_NO_VIDEO_FRAME || (errorCode >= 10050 && errorCode <= 10065);
    const bool hostDisplaySwitch = static_cast<uint32_t>(errorCode) == 0xe04a5243u;
    const bool sourceSwitch = hostDisplaySwitch || (errorCode == ML_ERROR_GRACEFUL_TERMINATION &&
            std::chrono::steady_clock::now() < s_ActiveSession->m_WorkbenchCanvasPickReconnectUntil.load());
    s_ActiveSession->m_WorkbenchNetworkInterrupted.store(
            (networkError || sourceSwitch) && s_ActiveSession->m_WorkbenchMediaRendered.load());
    s_ActiveSession->m_WorkbenchHostDisplaySwitched.store(hostDisplaySwitch);
    if (hostDisplaySwitch) {
        SDL_LogInfo(SDL_LOG_CATEGORY_APPLICATION, "JavaRemote received an authenticated display switch notification");
        errorCode = ML_ERROR_GRACEFUL_TERMINATION;
    }
    unsigned int portFlags = LiGetPortFlagsFromTerminationErrorCode(errorCode);""")
    replace("streaming/session.cpp", """    s_ActiveSession->m_PortTestResults = LiTestClientConnectivity(CONN_TEST_SERVER, 443, portFlags);

    // Display the termination dialog""", """    s_ActiveSession->m_PortTestResults = s_ActiveSession->m_WorkbenchMode ? 0 :
            LiTestClientConnectivity(CONN_TEST_SERVER, 443, portFlags);

    // Display the termination dialog""")
    replace("streaming/session.cpp", """    s_ActiveSession->m_PortTestResults = LiTestClientConnectivity(CONN_TEST_SERVER, 443, portFlags);

    char failingPorts""", """    s_ActiveSession->m_PortTestResults = s_ActiveSession->m_WorkbenchMode ? 0 :
            LiTestClientConnectivity(CONN_TEST_SERVER, 443, portFlags);

    char failingPorts""")
    replace("streaming/video/ffmpeg-renderers/pacer/pacer.cpp", "    m_VideoStats->renderedFrames++;", """    m_VideoStats->renderedFrames++;
    if (auto* session = Session::get()) session->workbenchFrameRendered();""")
    if options.verify:
        replace("streaming/video/ffmpeg-renderers/pacer/pacer.cpp", '#include "streaming/session.h"', """#include "streaming/session.h"

void sampleWorkbenchPrivacyFrame(const AVFrame* frame);""")
        replace("streaming/video/ffmpeg-renderers/pacer/pacer.cpp", "    m_VsyncRenderer->releaseRenderLock();\n    uint64_t afterRender", """    m_VsyncRenderer->releaseRenderLock();
    sampleWorkbenchPrivacyFrame(frame);
    uint64_t afterRender""")

    replace("streaming/input/input.h", "    void raiseAllKeys();", """    void raiseAllKeys();
    void releaseMouseButtons();
    unsigned int m_WorkbenchButtonsDown = 0;""")
    replace("streaming/input/mouse.cpp", """    LiSendMouseButtonEvent(event->state == SDL_PRESSED ?
                               BUTTON_ACTION_PRESS :
                               BUTTON_ACTION_RELEASE,
                           button);
}

void SdlInputHandler::handleMouseMotionEvent""", """    if (LiSendMouseButtonEvent(event->state == SDL_PRESSED ? BUTTON_ACTION_PRESS : BUTTON_ACTION_RELEASE, button) == 0) {
        if (event->state == SDL_PRESSED) m_WorkbenchButtonsDown |= 1u << button;
        else m_WorkbenchButtonsDown &= ~(1u << button);
    }
}

void SdlInputHandler::releaseMouseButtons()
{
    for (int button = BUTTON_LEFT; button <= BUTTON_X2; ++button) {
        if (m_WorkbenchButtonsDown & (1u << button)) LiSendMouseButtonEvent(BUTTON_ACTION_RELEASE, button);
    }
    m_WorkbenchButtonsDown = 0;
}

void SdlInputHandler::handleMouseMotionEvent""")
    replace("streaming/session.cpp", '    std::string windowName = QString(m_Computer->name + " - Moonlight").toStdString();',
            '    std::string windowName = QStringLiteral("JavaRemote · 观看模式 · F8 开启控制").toUtf8().toStdString();')
    replace("streaming/session.cpp", "                      m_InputHandler->getAttachedGamepadMask(),", "                      0,")
    replace("streaming/session.cpp", "    // Now that we're about to stream, any SDL_QUIT event is expected", """    bool workbenchControl = false;
    const bool canvasPickSupported = m_WorkbenchMode && (LiGetHostFeatureFlags() & 0x20000000u);
    bool workbenchChoosingScreen = false;
    SDL_Point workbenchPickDown{-1, -1};
    std::chrono::steady_clock::time_point workbenchPickHintUntil{};
    auto showWorkbenchViewerTitle = [&]() {
        SDL_SetWindowTitle(m_Window, canvasPickSupported ? u8"JavaRemote · 观看模式 · F6 选屏 · F8 开启控制"
                                                        : u8"JavaRemote · 观看模式 · F8 开启控制");
    };
    auto setWorkbenchControl = [&](bool enabled) {
        if (workbenchControl == enabled) return;
        workbenchControl = enabled;
        if (!enabled) {
            m_InputHandler->raiseAllKeys();
            m_InputHandler->releaseMouseButtons();
        }
        m_InputHandler->setCaptureActive(enabled);
        if (enabled) SDL_SetWindowTitle(m_Window, canvasPickSupported ? u8"JavaRemote · 控制模式 · F6 选屏 · Esc 释放输入"
                                                                    : u8"JavaRemote · 控制模式 · Esc 释放输入");
        else showWorkbenchViewerTitle();
    };
    auto setWorkbenchScreenChoice = [&](bool choosing) {
        workbenchChoosingScreen = choosing;
        workbenchPickDown = {-1, -1};
        workbenchPickHintUntil = {};
        if (choosing) {
            setWorkbenchControl(false);
            SDL_SetWindowTitle(m_Window, u8"JavaRemote · 观看模式 · 点击显示器 · Esc 取消");
        } else showWorkbenchViewerTitle();
    };
    auto pickWorkbenchScreen = [&](SDL_Point point) {
        SDL_Rect encoded{0, 0, m_StreamConfig.width, m_StreamConfig.height};
        if (encoded.w <= 0 || encoded.h <= 0 || encoded.w > UINT16_MAX || encoded.h > UINT16_MAX) return;
        SDL_Rect video{0, 0, 0, 0};
        SDL_GetWindowSize(m_Window, &video.w, &video.h);
        if (video.w <= 0 || video.h <= 0) return;
        StreamUtils::scaleSourceToDestinationSurface(&encoded, &video);
        if (!SDL_PointInRect(&point, &video)) return;
        const auto x = uint16_t(int64_t(point.x - video.x) * encoded.w / video.w);
        const auto y = uint16_t(int64_t(point.y - video.y) * encoded.h / video.h);
        const auto now = std::chrono::steady_clock::now();
        m_WorkbenchCanvasPickReconnectUntil.store(now + std::chrono::seconds(15));
        if (LiSendJavaRemoteCanvasPick(x, y) == 0) {
            setWorkbenchScreenChoice(false);
            workbenchPickHintUntil = now + std::chrono::milliseconds(2500);
            SDL_SetWindowTitle(m_Window, u8"JavaRemote · 观看模式 · 正在切换显示器…");
        } else {
            m_WorkbenchCanvasPickReconnectUntil.store({});
        }
    };
    showWorkbenchViewerTitle();

    // Now that we're about to stream, any SDL_QUIT event is expected""")
    replace("streaming/session.cpp", "                m_InputHandler->notifyFocusLost();", """                setWorkbenchControl(false);
                if (workbenchChoosingScreen) setWorkbenchScreenChoice(false);
                m_InputHandler->notifyFocusLost();""")
    replace("streaming/session.cpp", """                m_InputHandler->setCaptureActive(true);
                needsFirstEnterCapture = false;""", """                m_InputHandler->setCaptureActive(workbenchControl);
                needsFirstEnterCapture = false;""")
    replace("streaming/session.cpp", """                    m_InputHandler->setCaptureActive(true);
                    needsPostDecoderCreationCapture = false;""", """                    m_InputHandler->setCaptureActive(workbenchControl);
                    needsPostDecoderCreationCapture = false;""")
    previous_key_handling = """            if (event.key.keysym.scancode == SDL_SCANCODE_F8) {
                if (event.type == SDL_KEYDOWN && !event.key.repeat && (SDL_GetWindowFlags(m_Window) & SDL_WINDOW_INPUT_FOCUS))
                    setWorkbenchControl(!workbenchControl);
            } else if (event.key.keysym.scancode == SDL_SCANCODE_ESCAPE && workbenchControl) {
                setWorkbenchControl(false);
            } else if (workbenchControl) {
                m_InputHandler->handleKeyEvent(&event.key);
            }"""
    session_source = content("streaming/session.cpp")
    key_handling = previous_key_handling if previous_key_handling in session_source else "            m_InputHandler->handleKeyEvent(&event.key);"
    replace("streaming/session.cpp", key_handling, """            if (event.type == SDL_KEYDOWN && event.key.keysym.scancode == SDL_SCANCODE_Q
                    && (event.key.keysym.mod & KMOD_CTRL) && (event.key.keysym.mod & KMOD_ALT)
                    && (event.key.keysym.mod & KMOD_SHIFT)) {
                goto DispatchDeferredCleanup;
            }
            if (event.key.keysym.scancode == SDL_SCANCODE_F6 && canvasPickSupported) {
                if (event.type == SDL_KEYDOWN && !event.key.repeat && m_WorkbenchMediaRendered.load() &&
                        (SDL_GetWindowFlags(m_Window) & SDL_WINDOW_INPUT_FOCUS) &&
                        std::chrono::steady_clock::now() >= workbenchPickHintUntil)
                    setWorkbenchScreenChoice(!workbenchChoosingScreen);
            } else if (event.key.keysym.scancode == SDL_SCANCODE_ESCAPE && workbenchChoosingScreen) {
                if (event.type == SDL_KEYDOWN) setWorkbenchScreenChoice(false);
            } else if (workbenchChoosingScreen || std::chrono::steady_clock::now() < workbenchPickHintUntil) {
                // Picking a display keeps all remote input paused.
            } else if (event.key.keysym.scancode == SDL_SCANCODE_F7 && (LiGetHostFeatureFlags() & 0x40000000u)) {
                if (event.type == SDL_KEYDOWN && !event.key.repeat && m_WorkbenchMediaRendered.load()
                        && (SDL_GetWindowFlags(m_Window) & SDL_WINDOW_INPUT_FOCUS)) {
                    LiSendJavaRemotePrivacyRequest(!(event.key.keysym.mod & KMOD_SHIFT));
                }
            } else if (event.key.keysym.scancode == SDL_SCANCODE_F8) {
                if (event.type == SDL_KEYDOWN && !event.key.repeat && m_WorkbenchMediaRendered.load()
                        && (SDL_GetWindowFlags(m_Window) & SDL_WINDOW_INPUT_FOCUS)) {
                    setWorkbenchControl(!workbenchControl);
                }
            } else if (event.key.keysym.scancode == SDL_SCANCODE_ESCAPE && workbenchControl) {
                setWorkbenchControl(false);
            } else if (workbenchControl) {
                m_InputHandler->handleKeyEvent(&event.key);
            }""")
    replace("streaming/session.cpp", "            m_InputHandler->handleMouseButtonEvent(&event.button);", """            if (workbenchChoosingScreen && event.button.windowID == SDL_GetWindowID(m_Window) &&
                    event.button.button == SDL_BUTTON_LEFT) {
                const SDL_Point point{event.button.x, event.button.y};
                if (event.type == SDL_MOUSEBUTTONDOWN) workbenchPickDown = point;
                else {
                    const auto started = workbenchPickDown;
                    workbenchPickDown = {-1, -1};
                    if (started.x >= 0 && started.y >= 0 && qAbs(started.x - point.x) <= 8 && qAbs(started.y - point.y) <= 8)
                        pickWorkbenchScreen(point);
                }
            } else if (workbenchControl) m_InputHandler->handleMouseButtonEvent(&event.button);""")
    for method, field in [("handleMouseMotionEvent", "motion"),
                          ("handleMouseWheelEvent", "wheel"), ("handleTouchFingerEvent", "tfinger")]:
        replace("streaming/session.cpp", f"            m_InputHandler->{method}(&event.{field});",
                f"            if (workbenchControl) m_InputHandler->{method}(&event.{field});")
    for method, field in [("handleControllerAxisEvent", "caxis"), ("handleControllerButtonEvent", "cbutton"),
                          ("handleControllerSensorEvent", "csensor"), ("handleControllerTouchpadEvent", "ctouchpad"),
                          ("handleJoystickBatteryEvent", "jbattery"), ("handleControllerDeviceEvent", "cdevice"),
                          ("handleJoystickArrivalEvent", "jdevice")]:
        replace("streaming/session.cpp", f"            m_InputHandler->{method}(&event.{field});\n", "")
    replace("streaming/session.cpp", "    // Raise any keys that are still down\n    m_InputHandler->raiseAllKeys();",
            "    // Release the viewer's held keys and mouse buttons before disconnecting.\n    m_InputHandler->raiseAllKeys();\n    m_InputHandler->releaseMouseButtons();")
    replace("streaming/session.cpp", "    SDL_Event event;\n    for (;;) {", """#ifdef JRC_WORKBENCH_VERIFICATION
    WorkbenchInputProbe inputProbe(m_WorkbenchMode &&
            m_Computer->activeAddress.toString() == QStringLiteral("127.0.0.1:54989") &&
            qEnvironmentVariableIsSet("JRC_WORKBENCH_VERIFY_INPUT"));
#endif
    SDL_Event event;
    for (;;) {
        if (workbenchPickHintUntil.time_since_epoch().count() &&
                std::chrono::steady_clock::now() >= workbenchPickHintUntil) {
            workbenchPickHintUntil = {};
            showWorkbenchViewerTitle();
        }
#ifdef JRC_WORKBENCH_VERIFICATION
        inputProbe.advance(m_Window, workbenchControl, m_WorkbenchMediaRendered.load());
#endif""")
    replace("streaming/session.cpp", "        switch (event.type) {\n        case SDL_QUIT:", """#ifdef JRC_WORKBENCH_VERIFICATION
        if (inputProbe.consumeEcho(m_Window, event)) continue;
#endif
        switch (event.type) {
        case SDL_QUIT:""")

    replace("gui/StreamSegue.qml", "    property bool quitAfter : false", """    property bool quitAfter : false
    property var workbenchPreparationFailed
    property var workbenchCancelled
    property bool workbenchStarting: false""")
    replace("gui/StreamSegue.qml", "            if (streamSegueErrorDialog.text) {", """            if (streamSegueErrorDialog.text && !workbenchPreparationFailed) {""")
    replace("gui/StreamSegue.qml", "            session.start()", """            workbenchStarting = true
            session.start()""")
    replace("gui/StreamSegue.qml", "            if (!session.initialize(window)) {", """            if (!session.initialize(window)) {
                if (workbenchPreparationFailed) workbenchPreparationFailed(streamSegueErrorDialog.text)""")
    replace("gui/StreamSegue.qml", "        session.readyForDeletion.connect(sessionReadyForDeletion)\n", "")
    replace("gui/StreamSegue.qml", "    StackView.onDeactivating: {", """    Connections {
        target: session
        function onReadyForDeletion() { sessionReadyForDeletion() }
    }

    StackView.onDeactivating: {""")
    replace("gui/StreamSegue.qml", "                sessionFinished(0);\n                sessionReadyForDeletion();",
            "                sessionReadyForDeletion();\n                sessionFinished(0);")
    replace("gui/StreamSegue.qml", """    Label {
        id: hintText""", """    Button {
        anchors.bottom: hintText.top
        anchors.bottomMargin: 16
        anchors.horizontalCenter: parent.horizontalCenter
        visible: workbenchCancelled && workbenchStarting && stageSpinner.visible
        text: "取消连接"
        onClicked: {
            workbenchCancelled()
            session.interrupt()
        }
    }

    Label {
        id: hintText""")
    replace("gui/StreamSegue.qml", "    property bool workbenchStarting: false", """    property bool workbenchStarting: false

    function cancelWorkbenchConnection() {
        if (!workbenchCancelled) return false
        workbenchCancelled()
        if (workbenchStarting) {
            session.interrupt()
        } else {
            streamLoader.active = false
            startSessionTimer.stop()
            workbenchPreparationFailed(\"\")
            sessionReadyForDeletion()
            sessionFinished(0)
        }
        return true
    }""")
    replace("gui/StreamSegue.qml", """        visible: workbenchCancelled && workbenchStarting && stageSpinner.visible
        text: "取消连接"
        onClicked: {
            workbenchCancelled()
            session.interrupt()
        }""", """        visible: !!workbenchCancelled
        text: "取消连接"
        onClicked: cancelWorkbenchConnection()""")
    replace("gui/main.qml", """        Keys.onEscapePressed: {
            if (depth > 1) {
                goBack()
            }""", """        Keys.onEscapePressed: {
            if (depth > 1) {
                if (!currentItem.cancelWorkbenchConnection || !currentItem.cancelWorkbenchConnection()) goBack()
            }""")

    workbench = app / "workbench"
    qsb = ROOT / "tools" / "qt-msvc" / "sdk" / "bin" / "qsb.exe"
    if not qsb.is_file():
        raise SystemExit("Qt 6.12 MSVC Shader Tools (qsb.exe) are required for the workbench glass material.")
    shutil.copytree(INTEGRATION / "ui", workbench, dirs_exist_ok=True)
    if options.verify:
        for source in (INTEGRATION / "verification").glob("Workbench*.*"):
            if source.suffix in {".cpp", ".hpp"}:
                shutil.copyfile(source, workbench / source.name)
    subprocess.run([qsb, "--glsl", "120,150,300es", "--hlsl", "50", "--msl", "12",
                    "-o", workbench / "glass.frag.qsb", workbench / "glass.frag"], check=True)
    for path, contents in pending.items():
        if path.read_text(encoding="utf-8") != contents:
            path.write_text(contents, encoding="utf-8", newline="\n")
    print(f"JavaRemote workbench prepared at {SOURCE}")


if __name__ == "__main__":
    main()
