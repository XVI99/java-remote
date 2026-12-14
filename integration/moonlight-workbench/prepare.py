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

    # Only a verification build can impair its own loopback receive queue.
    # Always stage the locked original for a non-verification rebuild.
    receive = "    bool encrypted;\n\n    encrypted = !!(EncryptionFeaturesEnabled & SS_ENC_VIDEO);"
    replace_common("src/VideoStream.c", receive, receive + ("""
    const bool testBlackout = RemoteAddr.ss_family == AF_INET &&
        ntohl(((struct sockaddr_in*)&RemoteAddr)->sin_addr.s_addr) == INADDR_LOOPBACK &&
        getenv("JRC_WORKBENCH_VERIFY_LOOPBACK") && getenv("JRC_WORKBENCH_VERIFY_PACKET_LOSS");
""" if options.verify else ""))
    if options.verify:
        anchor = "            firstDataTimeMs = PltGetMillis();\n        }"
        replace_common("src/VideoStream.c", anchor, anchor + """
        // Drop real datagrams (including parity) for ten 120 ms bursts.
        // No modification to the sender, NIC, OS queues or rate reports.
        if (testBlackout) {
            uint64_t age = PltGetMillis() - firstDataTimeMs;
            if (age >= 8000 && age < 18000 && age % 1000 < 120) {
                continue;
            }
        }""")

    # The pinned video queue exports these atomics but never increments
    # them. Record only completed recovery and final frame abandonment,
    # never a speculative prediction that out-of-order packets could undo.
    drop = "            // Report the final status of the FEC queue before dropping this frame"
    for branch in ("if (queue->pendingFecBlockList.count != 0) {", "if (fecCurrentBlockNumber != expectedFecBlockNumber) {"):
        anchor = "        " + branch + "\n" + drop
        replace_common("src/RtpVideoQueue.c", anchor, anchor +
                       "\n            atomic_fetch_add_explicit(&queue->stats.packetCountFecFailed, 1, memory_order_relaxed);")
    recovered = "        if (reconstructFrame(queue) == 0) {"
    replace_common("src/RtpVideoQueue.c", recovered, recovered + """
            if (queue->bufferDataPackets > queue->receivedDataPackets) {
                atomic_fetch_add_explicit(&queue->stats.packetCountFecRecovered,
                    queue->bufferDataPackets - queue->receivedDataPackets, memory_order_relaxed);
            }""")
    replace_common("src/ControlStream.c", "#define CONN_STATUS_SAMPLE_PERIOD 3000", """#define CONN_STATUS_SAMPLE_PERIOD 3000
// Publish the monotonic millisecond stamp and the report as one atomic snapshot.
static atomic_ullong jrcLossReport;
static uint32_t jrcIntervalBase;
uint32_t LiJavaRemoteLossReport(void) {
    const uint64_t snapshot = atomic_load_explicit(&jrcLossReport, memory_order_relaxed);
    const uint32_t age = (uint32_t)PltGetMillis() - (uint32_t)(snapshot >> 32);
    return age < 2u * CONN_STATUS_SAMPLE_PERIOD ? (uint32_t)snapshot : 0;
}""")
    replace_common("src/ControlStream.c", "    atomic_store_explicit(&lastEnetRtt, 0, memory_order_relaxed);",
                   """    atomic_store_explicit(&lastEnetRtt, 0, memory_order_relaxed);
    jrcIntervalBase = 0;
    atomic_store_explicit(&jrcLossReport, 0, memory_order_relaxed);""")
    replace_common("src/ControlStream.c", "        intervalStartTimeMs = now;", """
        // Upstream counts the frame index jump after a pause in the next interval.
        // Keep its status callbacks untouched but exclude the gap for rate control.
        const uint32_t sampledFrames = lastSeenFrame - jrcIntervalBase;
        if (intervalTotalFrameCount != 0 && sampledFrames >= 10 &&
            intervalGoodFrameCount >= 0 && (uint32_t)intervalGoodFrameCount <= sampledFrames &&
            now - intervalStartTimeMs <= 2u * CONN_STATUS_SAMPLE_PERIOD) {
            const uint32_t loss = 100u - (uint32_t)((uint64_t)intervalGoodFrameCount * 100u / sampledFrames);
            // Retain the sequence across expired intervals. Zero means no report.
            const uint32_t previous = (uint32_t)atomic_load_explicit(&jrcLossReport, memory_order_relaxed);
            const uint32_t next = (previous & 0xffffff00u) + 0x100u;
            const uint32_t report = (next ? next : 0x100u) | loss;
            atomic_store_explicit(&jrcLossReport, (now << 32) | report, memory_order_relaxed);
        }
        jrcIntervalBase = now - intervalStartTimeMs > 2u * CONN_STATUS_SAMPLE_PERIOD ? frameIndex - 1u : lastSeenFrame;
        intervalStartTimeMs = now;""")
    control_anchor = "// Called by the input stream to send a packet for Gen 5+ servers"
    replace_common("src/ControlStream.c", control_anchor, """int LiJavaRemoteRateSupported(void) {
    return IS_SUNSHINE() && encryptedControlStream && (SunshineFeatureFlags & 0x08000000u) &&
           (EncryptionFeaturesEnabled & SS_ENC_CONTROL_V2);
}

int LiSendJavaRemoteMode(int control) {
    if (!IS_SUNSHINE() || !encryptedControlStream || !(SunshineFeatureFlags & 0x04000000u) ||
        !(EncryptionFeaturesEnabled & SS_ENC_CONTROL_V2)) return LI_ERR_UNSUPPORTED;
    const uint8_t request = control ? 1 : 0;
    return sendMessageAndForget(0x4a74, sizeof(request), &request, CTRL_CHANNEL_GENERIC,
                                ENET_PACKET_FLAG_RELIABLE, false) ? 0 : -1;
}

int LiJavaRemoteMinimumRate(void) {
    return LiJavaRemoteRateSupported() && (SunshineFeatureFlags & 0x02000000u) ? 100 : 200;
}

int LiSendJavaRemoteRate(uint16_t permille) {
    if (!LiJavaRemoteRateSupported() || permille < LiJavaRemoteMinimumRate() || permille > 1000) return LI_ERR_UNSUPPORTED;
    const uint8_t request[] = { (uint8_t)(permille >> 8), (uint8_t)permille };
    return sendMessageAndForget(0x4a73, sizeof(request), request, CTRL_CHANNEL_GENERIC,
                                ENET_PACKET_FLAG_RELIABLE, false) ? 0 : -1;
}

int LiSendJavaRemotePrivacyRequest(int enabled) {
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

    replace("app.pro", "    TARGET = Moonlight", "    TARGET = giantsRemoteClient")
    replace("app.pro", "QMAKE_TARGET_DESCRIPTION = Moonlight Game Streaming Client", "QMAKE_TARGET_DESCRIPTION = giantsRemote")
    replace("app.pro", "QMAKE_TARGET_PRODUCT = Moonlight", "QMAKE_TARGET_PRODUCT = giantsRemote")
    replace("app.pro", "QMAKE_TARGET_COMPANY = Moonlight Game Streaming Project", "QMAKE_TARGET_COMPANY = giantsRemote")
    replace("app.pro", "    RC_ICONS = moonlight.ico", "    RC_ICONS = workbench/JavaRemote.ico")
    replace("main.cpp", 'app.setWindowIcon(QIcon(":/res/moonlight.svg"));', 'app.setWindowIcon(QIcon(":/jrc/app-icon.png"));')
    replace("streaming/session.cpp", '''    QSvgRenderer svgIconRenderer(QString(":/res/moonlight.svg"));
    QImage svgImage(ICON_SIZE, ICON_SIZE, QImage::Format_RGBA8888);
    svgImage.fill(0);

    QPainter svgPainter(&svgImage);
    svgIconRenderer.render(&svgPainter);''', '''    QImage svgImage(":/jrc/app-icon.png");
    svgImage = svgImage.scaled(ICON_SIZE, ICON_SIZE, Qt::KeepAspectRatio, Qt::SmoothTransformation)
                       .convertToFormat(QImage::Format_RGBA8888);''')
    replace("app.pro", "    resources.qrc \\", "    workbench/workbench.qrc \\\n    resources.qrc \\")
    pending[app / "app.pro"] = content("app.pro") + "\nQT += multimedia\nSOURCES += workbench/FramePublisher.cpp workbench/TextureSurface.cpp workbench/WorkbenchTray.cpp\nwin32:LIBS += -lshell32\nHEADERS += workbench/TextureSurface.hpp workbench/D3DTextureWriter.hpp workbench/WorkbenchTray.hpp workbench/RecoveryClock.hpp workbench/StreamPolicy.hpp workbench/LocalAccess.hpp workbench/RemoteSession.hpp workbench/WorkbenchChannel.hpp workbench/PeerServices.hpp workbench/FrameStore.hpp workbench/FrameTiming.hpp workbench/FrameSource.hpp workbench/RemoteWorkspace.hpp workbench/RemoteVideoItem.hpp\n"
    replace("main.cpp", "#include <QQmlApplicationEngine>", '#include "workbench/LocalAccess.hpp"\n#include "workbench/WorkbenchTray.hpp"\n#include "workbench/RecoveryClock.hpp"\n#include "workbench/RemoteSession.hpp"\n#include "workbench/PeerServices.hpp"\n#include "workbench/RemoteWorkspace.hpp"\n#include "workbench/RemoteVideoItem.hpp"\n#include "workbench/TextureSurface.hpp"\n#include <QQmlApplicationEngine>')
    replace("main.cpp", '    qmlRegisterType<ComputerModel>("ComputerModel", 1, 0, "ComputerModel");',
            '    qmlRegisterType<RemoteWorkspace>("JavaRemoteLocal", 1, 0, "RemoteWorkspace");\n    qmlRegisterUncreatableType<DisplayGroup>("JavaRemoteLocal", 1, 0, "DisplayGroup", "Owned display group");\n    qmlRegisterUncreatableType<FrameSource>("JavaRemoteLocal", 1, 0, "FrameSource", "Owned decoded frames");\n    qmlRegisterType<PeerServices>("JavaRemoteLocal", 1, 0, "PeerServices");\n    qmlRegisterType<RemoteSession>("JavaRemoteLocal", 1, 0, "RemoteSession");\n    qmlRegisterType<RecoveryClock>("JavaRemoteLocal", 1, 0, "RecoveryClock");\n    qmlRegisterType<WorkbenchTray>("JavaRemoteLocal", 1, 0, "WorkbenchTray");\n    qmlRegisterType<LocalAccess>("JavaRemoteLocal", 1, 0, "LocalAccess");\n    qmlRegisterType<ComputerModel>("ComputerModel", 1, 0, "ComputerModel");')
    replace("main.cpp", "    QQmlApplicationEngine engine;", '    qputenv("QT_MEDIA_BACKEND", "windows");\n    QQmlApplicationEngine engine;')
    replace("main.cpp", '    qmlRegisterType<RemoteWorkspace>("JavaRemoteLocal", 1, 0, "RemoteWorkspace");', '    qmlRegisterType<TextureSurface>("JavaRemoteLocal", 1, 0, "TextureSurface");\n    qmlRegisterType<RemoteVideoItem>("JavaRemoteLocal", 1, 0, "RemoteVideoItem");\n    qmlRegisterType<RemoteWorkspace>("JavaRemoteLocal", 1, 0, "RemoteWorkspace");')
    replace("backend/computermanager.h", "void pairHost(NvComputer* computer, QString pin);", "void pairHost(NvComputer* computer, QString pin, QByteArray expectedCertificate = {});")
    replace("backend/computermanager.cpp", "PendingPairingTask(ComputerManager* computerManager, NvComputer* computer, QString pin)", "PendingPairingTask(ComputerManager* computerManager, NvComputer* computer, QString pin, QByteArray expectedCertificate)")
    replace("backend/computermanager.cpp", "          m_Pin(pin)", "          m_Pin(pin), m_ExpectedCertificate(expectedCertificate)")
    replace("backend/computermanager.cpp", "        NvPairingManager pairingManager(m_Computer);", """        NvComputer snapshot;
        { QReadLocker lock(&m_Computer->lock); snapshot=*m_Computer; }
        QSslCertificate pairedCertificate;
        NvPairingManager pairingManager(&snapshot);""")
    replace("backend/computermanager.cpp", "pairingManager.pair(m_Computer->appVersion, m_Pin, m_Computer->serverCert)", "pairingManager.pair(snapshot.appVersion, m_Pin, pairedCertificate, m_ExpectedCertificate)")
    replace("backend/computermanager.cpp", "    QString m_Pin;", "    QString m_Pin;\n    QByteArray m_ExpectedCertificate;")
    replace("backend/computermanager.cpp", "           case NvPairingManager::PairState::PAIRED:\n               // Persist", """           case NvPairingManager::PairState::PAIRED:
               {
                   QWriteLocker lock(&m_Computer->lock);
                   m_Computer->serverCert = pairedCertificate;
                   m_Computer->pairState = NvComputer::PS_PAIRED;
               }
               // Persist""")
    replace("backend/computermanager.cpp", "void ComputerManager::pairHost(NvComputer* computer, QString pin)", "void ComputerManager::pairHost(NvComputer* computer, QString pin, QByteArray expectedCertificate)")
    replace("backend/computermanager.cpp", "new PendingPairingTask(this, computer, pin)", "new PendingPairingTask(this, computer, pin, expectedCertificate)")
    replace("backend/nvpairingmanager.h", "pair(QString appVersion, QString pin, QSslCertificate& serverCert);", "pair(QString appVersion, QString pin, QSslCertificate& serverCert, const QByteArray& expectedCertificate = {});")
    replace("backend/nvpairingmanager.cpp", "NvPairingManager::pair(QString appVersion, QString pin, QSslCertificate& serverCert)", "NvPairingManager::pair(QString appVersion, QString pin, QSslCertificate& serverCert, const QByteArray& expectedCertificate)")
    replace("backend/nvpairingmanager.cpp", "#include <QDebug>", "#include <QDebug>\n#include <QCryptographicHash>")
    replace("backend/nvpairingmanager.cpp", "            // Pin this cert for TLS until pairing is complete.", """            if (!expectedCertificate.isEmpty() &&
                    QCryptographicHash::hash(unverifiedServerCert.toDer(), QCryptographicHash::Sha256) != expectedCertificate) {
                return PairState::FAILED;
            }

            // Pin this cert for TLS until pairing is complete.""")
    replace("streaming/video/ffmpeg.cpp", '#include "ffmpeg.h"', '#include "ffmpeg.h"\nbool publishWorkbenchFrame(const AVFrame* frame);')
    replace("streaming/video/ffmpeg.cpp", "                    m_Pacer->submitFrame(frame);", """                    // Shared viewers are presented by Qt. Do not render the same full canvas
                    // a second time into the hidden SDL window.
                    if (publishWorkbenchFrame(frame)) {
                        if (auto* active = Session::get()) active->workbenchFrameRendered();
#ifdef JRC_WORKBENCH_VERIFICATION
                        extern void sampleWorkbenchPrivacyFrame(const AVFrame*);
                        if (qEnvironmentVariableIsSet("JRC_WORKBENCH_VERIFY_PRIVACY")) sampleWorkbenchPrivacyFrame(frame);
#endif
                        av_frame_free(&frame);
                    } else {
                        m_Pacer->submitFrame(frame);
                    }""")
    replace("main.cpp", '        engine.rootContext()->setContextProperty("initialView", initialView);', '''        engine.rootContext()->setContextProperty("managedViewer", !qEnvironmentVariableIsEmpty("JRC_WORKBENCH_SESSION_KEY"));
        engine.rootContext()->setContextProperty("workbenchInitialControl", qEnvironmentVariable("JRC_WORKBENCH_CONTROL") != QStringLiteral("0"));
        engine.rootContext()->setContextProperty("initialView", initialView);''')
    replace("main.cpp", "    return err;", """    // Distinguish normal quit from a forced exit with status 0.
    if (err == 0 && qEnvironmentVariableIsEmpty("JRC_WORKBENCH_SESSION_KEY") &&
        qEnvironmentVariableIntValue("JRC_WORKBENCH_SUPERVISED") == 1) return 0x4a52;
    return err;""")
    replace("main.cpp", 'setOrganizationName("Moonlight Game Streaming Project")', 'setOrganizationName("JavaRemote")')
    replace("main.cpp", 'setOrganizationDomain("moonlight-stream.com")', 'setOrganizationDomain("javaremote.local")')
    # Keep the original settings namespace and already-paired client identity.
    replace("main.cpp", 'setApplicationName("Moonlight")', 'setApplicationName("JavaRemoteClient");\n    QGuiApplication::setApplicationDisplayName("giantsRemote")')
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
    bitrateKbps = settings.value(SER_BITRATE, getDefaultBitrate(width, height, fps, enableYUV444)).toInt();""")
    verify_declaration = 'class QObject;\nvoid startWorkbenchProbe(QObject* root);\nint runWorkbenchViewerFixture();\n'
    verify_hook = '\n        if (qEnvironmentVariableIsEmpty("JRC_WORKBENCH_SESSION_KEY")) startWorkbenchProbe(engine.rootObjects().first());'
    image_started = '        if (engine.rootObjects().isEmpty())\n            return -1;'
    project_file = app / "app.pro"
    verify_source = ("\nQT += testlib\nDEFINES += JRC_WORKBENCH_VERIFICATION\n"
                     "SOURCES += workbench/WorkbenchProbe.cpp workbench/WorkbenchInputProbe.cpp workbench/WorkbenchPrivacyProbe.cpp workbench/WorkbenchWindowProbe.cpp\n"
                     "HEADERS += workbench/WorkbenchInputProbe.hpp\n")
    if options.verify:
        # A real Explorer is desktop-specific. Check the native icon without
        # loading any workbench, networking, or foreground user interface.
        replace("main.cpp", "    QQmlApplicationEngine engine;", """    if (qEnvironmentVariableIsSet("JRC_WORKBENCH_VERIFY_TRAY_REGISTRATION")) {
        qputenv("JRC_WORKBENCH_VERIFY_NATIVE_TRAY", "1");
        QWindow hidden;
        WorkbenchTray tray;
        tray.attach(&hidden);
        return tray.hideToTray() && !hidden.isVisible() ? 0 : 7;
    }
    QQmlApplicationEngine engine;""")
        replace("main.cpp", "#include <QQmlApplicationEngine>", verify_declaration + "#include <QQmlApplicationEngine>")
        replace("main.cpp", image_started, image_started + verify_hook)
        pending[project_file] = content("app.pro") + verify_source
        replace("main.cpp", "    SDL_SetMainReady();", """    SDL_SetMainReady();
    if (qEnvironmentVariableIsSet("JRC_WORKBENCH_VERIFY_CLIPBOARD_STATION")) {
        extern int checkPrivateClipboard();
        return checkPrivateClipboard();
    }""")
        replace("main.cpp", "    QQmlApplicationEngine engine;", """    if (!qEnvironmentVariableIsEmpty("JRC_WORKBENCH_SESSION_KEY") &&
            qEnvironmentVariableIsSet("JRC_WORKBENCH_VERIFY_WINDOWS")) return runWorkbenchViewerFixture();
    QQmlApplicationEngine engine;""")
    replace("gui/main.qml", "    width: 1280\n    height: 600", """    width: 1120
    height: 690
    minimumWidth: 720
    minimumHeight: 530
    color: Application.styleHints.colorScheme === Qt.ColorScheme.Dark ? "#152037" : "#e6eef8" """.rstrip())
    # Only the upstream settings view consumes this optional discovery pass.
    # The streaming process still negotiates the decoder when starting each stream.
    replace("gui/main.qml", "        if (isGuiLaunch) {\n            // Display any modal dialogs",
            "        if (isGuiLaunch && initialView !== 'qrc:/jrc/Workbench.qml') {\n            // Display any modal dialogs")
    replace("gui/main.qml", "    function doEarlyInit() {", """    function doEarlyInit() {
        StreamingPreferences.enableMdns = false
        StreamingPreferences.detectNetworkBlocking = false
        StreamingPreferences.richPresence = false
        StreamingPreferences.absoluteMouseMode = true
        StreamingPreferences.windowMode = StreamingPreferences.WM_WINDOWED""")
    replace("gui/main.qml", "    Component.onCompleted: {\n        // Show the window according to the user's preferences", """    Component.onCompleted: {
        if (managedViewer) return
        // Show the window according to the user's preferences""")
    main_qml = content("gui/main.qml")
    if main_qml.count("                quitConfirmationDialog.open()") != 2:
        raise ValueError("Expected the two locked keyboard quit handlers.")
    pending[app / "gui/main.qml"] = main_qml.replace(
        "                quitConfirmationDialog.open()", "                window.requestAppClose()")
    replace("gui/main.qml", "    property bool pollingActive: false", """    property bool pollingActive: false
    property bool workbenchExitApproved: false

    function requestAppClose() {
        if (initialView === 'qrc:/jrc/Workbench.qml') {
            const workbench = stackView.get(0)
            if (workbench) workbench.requestAppClose()
        } else {
            quitConfirmationDialog.open()
        }
    }

    onClosing: close => {
        if (initialView === 'qrc:/jrc/Workbench.qml' && !workbenchExitApproved) {
            close.accepted = false
            requestAppClose()
        }
    }""")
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
    Q_INVOKABLE QVariantMap workbenchDeviceAtAddress(const QString& address, int port, const QString& certificate) const;
    Q_INVOKABLE void pairAccountComputer(int row, const QString& pin, const QString& certificate);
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
#include <QCryptographicHash>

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
                {"address", computer->activeAddress.toString()},
                {"hasCertificate",!computer->serverCert.isNull()},
                {"certificate",QString::fromLatin1(QCryptographicHash::hash(computer->serverCert.toDer(),QCryptographicHash::Sha256).toHex())}};
    }
    return {};
}

QVariantMap ComputerModel::workbenchDeviceAtAddress(const QString& address, int port, const QString& certificate) const
{
    // Only join a live stream endpoint to an authenticated account record. A cached
    // LAN/manual address or a different port must not win over the verified endpoint.
    QString candidate;
    for (auto* computer : m_Computers) {
        QReadLocker lock(&computer->lock);
        if (computer->state != NvComputer::CS_ONLINE || computer->activeAddress.address() != address ||
                computer->activeAddress.port() != port || computer->uuid.isEmpty()) continue;
        candidate = computer->uuid;
        if (!computer->serverCert.isNull() &&
            QString::fromLatin1(QCryptographicHash::hash(computer->serverCert.toDer(),QCryptographicHash::Sha256).toHex()) == certificate) break;
    }
    return candidate.isEmpty() ? QVariantMap{} : workbenchDevice(candidate);
}

void ComputerModel::pairAccountComputer(int row, const QString& pin, const QString& certificate)
{
    if(row<0 || row>=m_Computers.size() || certificate.size()!=64) return;
    const auto digest=QByteArray::fromHex(certificate.toLatin1());
    if(digest.size()!=32) return;
    m_ComputerManager->pairHost(m_Computers.at(row),pin,digest);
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

    replace("backend/nvhttp.h", "QString& rtspSessionUrl);",
            "QString& rtspSessionUrl, const QString& screen = {});")
    replace("backend/nvhttp.cpp", "QString& rtspSessionUrl)",
            "QString& rtspSessionUrl, const QString& screen)")
    replace("backend/nvhttp.cpp", '"&mode="+QString::number(streamConfig->width)',
            '(screen.isEmpty() ? QString() : QStringLiteral("&jrcScreen=") + screen) +\n'
            '                                   "&mode="+QString::number(streamConfig->width)')
    replace("backend/nvhttp.cpp", '    rtspSessionUrl = getXmlString(response, "sessionUrl0");',
            """    if (!screen.isEmpty() && getXmlString(response, "jrcScreen") != screen) {
        throw GfeHttpResponseException(409, "The host could not confirm the selected display");
    }
    rtspSessionUrl = getXmlString(response, "sessionUrl0");""")
    replace("streaming/session.cpp", "                      rtspSessionUrl);",
            "                      rtspSessionUrl, m_WorkbenchScreen);")
    replace("streaming/session.h", "#include <QMap>", "#include <atomic>\n#include <chrono>\n#include <QMap>")
    replace("streaming/session.h", "    Q_INVOKABLE void interrupt();", """    Q_INVOKABLE void interrupt();
    Q_PROPERTY(bool workbenchMode MEMBER m_WorkbenchMode)
    Q_PROPERTY(bool workbenchInitialControl MEMBER m_WorkbenchInitialControl)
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
#include "workbench/WorkbenchChannel.hpp"
#include "workbench/WorkbenchInputState.hpp"
#include "workbench/StreamPolicy.hpp"
#include "workbench/PairedDesktopClient.hpp"
extern "C" int LiJavaRemoteRateSupported(void);
extern "C" int LiJavaRemoteMinimumRate(void);
extern "C" int LiSendJavaRemoteMode(int control);
extern "C" int LiSendJavaRemoteRate(uint16_t permille);
extern "C" uint32_t LiJavaRemoteLossReport(void);
#ifdef Q_OS_WIN
#ifndef NOMINMAX
#define NOMINMAX
#endif
#include <SDL_syswm.h>
#endif
extern "C" int LiSendJavaRemotePrivacyRequest(int enabled);
extern "C" int LiSendJavaRemoteCanvasPick(uint16_t x, uint16_t y);
#ifdef JRC_WORKBENCH_VERIFICATION
#include "workbench/WorkbenchInputProbe.hpp"
#endif""")
    replace("streaming/session.cpp", "    m_StreamConfig.fps = m_Preferences->fps;", """    m_StreamConfig.fps = m_Preferences->fps;
    if (m_WorkbenchMode) {
        WorkbenchChannel timing;
        if (timing.attach()) timing.setFrameRate(m_StreamConfig.fps);
    }""")
    replace("streaming/session.cpp", "    m_StreamConfig.height = m_Preferences->height;", """    m_StreamConfig.height = m_Preferences->height;
    if (m_WorkbenchMode && !m_Computer->serverCert.isNull() && !m_Computer->isNvidiaServerSoftware) {
        try {
            PairedDesktopClient peer(*m_Computer);
            const auto metadata = peer.request(QStringLiteral("/jrc/desktop"));
            if (metadata.value("protocol").toInt() == 1) {
                const auto view = StreamPolicy::plan(metadata.value("displays").toArray(),
                        QSize(m_StreamConfig.width, m_StreamConfig.height), qEnvironmentVariable("JRC_WORKBENCH_SCREEN"));
                auto size = view.size;
                m_WorkbenchScreen = view.key;
                WorkbenchChannel route;
                if (route.attach()) route.setScreen(view.key, view.selectable);
#ifdef JRC_WORKBENCH_VERIFICATION
                if (qEnvironmentVariableIsSet("JRC_WORKBENCH_VERIFY_WIDE") &&
                        m_Computer->activeAddress.toString() == QStringLiteral("127.0.0.1:54989")) {
                    // Stress the real encoder and decoder with the horizontal dual-2K raster.
                    // The fixture still captures a single physical display.
                    size = QSize(5120,1440);
                }
#endif
                m_StreamConfig.width = size.width();
                m_StreamConfig.height = size.height();
            }
        } catch (...) {
            qWarning("Display layout unavailable; keeping the requested stream size");
        }
    }""")
    replace("streaming/session.cpp", "    m_StreamConfig.bitrate = m_Preferences->bitrateKbps;", """    m_StreamConfig.bitrate = m_Preferences->bitrateKbps;
    if (m_WorkbenchMode && qEnvironmentVariableIntValue("JRC_WORKBENCH_ADAPTIVE") == 1) {
        const double factor = double(m_StreamConfig.width) * m_StreamConfig.height /
                              qMax(1, m_Preferences->width * m_Preferences->height);
        m_StreamConfig.bitrate = qBound(2000, qRound(m_StreamConfig.bitrate * qMax(1., factor)), 100000);
    }""")
    replace("streaming/session.cpp", "    if (m_StreamConfig.width >= 3840) {",
            "    if (m_StreamConfig.width >= 3840 && m_Computer->isNvidiaServerSoftware) {")
    replace("streaming/session.cpp", "    // NVENC will fail to initialize when any dimension exceeds 4096 using:", """    if (m_WorkbenchMode && (m_StreamConfig.width > 4096 || m_StreamConfig.height > 4096)) {
        m_SupportedVideoFormats.removeByMask(VIDEO_FORMAT_MASK_H264);
        if (m_SupportedVideoFormats.empty()) {
            emit displayLaunchError(tr("This monitor layout requires HEVC or AV1. Select a lower per-screen resolution."));
            return false;
        }
    }

    // NVENC will fail to initialize when any dimension exceeds 4096 using:""")
    if options.verify:
        replace("streaming/session.cpp", '#include "session.h"',
                '#define JRC_WORKBENCH_VERIFICATION\n#include "session.h"')
    replace("streaming/session.h", "    bool m_UnexpectedTermination;", """    bool m_UnexpectedTermination;
    QString m_WorkbenchScreen;
    bool m_WorkbenchMode = false;
    bool m_WorkbenchInitialControl = true;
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
            '    std::string windowName = QStringLiteral("giantsRemote · 远控窗口").toUtf8().toStdString();')
    replace("streaming/session.cpp", "void Session::exec()\n{", """void Session::exec()
{
    WorkbenchChannel workbenchChannel;
    const bool managedViewer = m_WorkbenchMode && workbenchChannel.attach();
    const bool sharedViewer = managedViewer && qEnvironmentVariableIsSet("JRC_WORKBENCH_SHARED_FRAMES");""")
    replace("streaming/session.cpp", "#endif\n\n    m_Window = SDL_CreateWindow(windowName.c_str(),", "#endif\n\n    if (sharedViewer) defaultWindowFlags |= SDL_WINDOW_HIDDEN;\n    m_Window = SDL_CreateWindow(windowName.c_str(),")
    replace("streaming/session.cpp", "                      m_InputHandler->getAttachedGamepadMask(),", "                      0,")
    replace("streaming/session.cpp", "    // Now that we're about to stream, any SDL_QUIT event is expected", """    WorkbenchInputState sharedInput([](const WorkbenchChannel::Input& event) {
        switch(event.type) {
        case WorkbenchChannel::Key: LiSendKeyboardEvent2(short(event.a|0x8000),event.b?KEY_ACTION_DOWN:KEY_ACTION_UP,char(event.c),0);break;
        case WorkbenchChannel::Pointer: LiSendMousePositionEvent(short(event.a),short(event.b),short(event.c),short(event.d));break;
        case WorkbenchChannel::Button: LiSendMouseButtonEvent(event.b?BUTTON_ACTION_PRESS:BUTTON_ACTION_RELEASE,event.a);break;
        case WorkbenchChannel::Wheel: if(event.a)LiSendHighResScrollEvent(short(event.a));if(event.b)LiSendHighResHScrollEvent(short(event.b));break;
        }
    });
    bool workbenchControl = false;
    uint64_t workbenchModeAt = 0;
    const bool canvasPickSupported = m_WorkbenchMode && (LiGetHostFeatureFlags() & 0x20000000u);
    bool workbenchChoosingScreen = false;
    SDL_Point workbenchPickDown{-1, -1};
    std::chrono::steady_clock::time_point workbenchPickHintUntil{};
    auto showWorkbenchViewerTitle = [&]() {
        SDL_SetWindowTitle(m_Window, canvasPickSupported ? u8"giantsRemote · 观看模式 · F6 选屏 · F8 开启控制"
                                                        : u8"giantsRemote · 观看模式 · F8 开启控制");
    };
    auto setWorkbenchControl = [&](bool enabled) {
        if (workbenchControl == enabled) return;
        workbenchControl = enabled;
        if (managedViewer) {
            LiSendJavaRemoteMode(enabled);
            workbenchModeAt = SDL_GetTicks64();
        }
        if (!enabled) {
            sharedInput.release();
            m_InputHandler->raiseAllKeys();
            m_InputHandler->releaseMouseButtons();
        }
        m_InputHandler->setCaptureActive(!sharedViewer && enabled && (SDL_GetWindowFlags(m_Window) & SDL_WINDOW_INPUT_FOCUS));
        if (enabled) SDL_SetWindowTitle(m_Window, canvasPickSupported ? u8"giantsRemote · 控制模式 · F6 选屏 · Esc 释放输入"
                                                                    : u8"giantsRemote · 控制模式 · Esc 释放输入");
        else showWorkbenchViewerTitle();
    };
    auto setWorkbenchScreenChoice = [&](bool choosing) {
        workbenchChoosingScreen = choosing;
        workbenchPickDown = {-1, -1};
        workbenchPickHintUntil = {};
        if (choosing) {
            setWorkbenchControl(false);
            SDL_SetWindowTitle(m_Window, u8"giantsRemote · 观看模式 · 点击显示器 · Esc 取消");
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
            SDL_SetWindowTitle(m_Window, u8"giantsRemote · 观看模式 · 正在切换显示器…");
        } else {
            m_WorkbenchCanvasPickReconnectUntil.store({});
        }
    };
    if (m_WorkbenchInitialControl) setWorkbenchControl(true);
    else showWorkbenchViewerTitle();
#ifdef Q_OS_WIN
    if (managedViewer) {
        SDL_SysWMinfo info{};
        SDL_VERSION(&info.version);
        if (SDL_GetWindowWMInfo(m_Window, &info)) workbenchChannel.setNativeWindow(quint64(quintptr(info.info.win.window)));
    }
#endif
#ifdef Q_OS_WIN
    std::unique_ptr<void, decltype(&CloseHandle)> workbenchOwner(
        sharedViewer ? OpenProcess(SYNCHRONIZE, FALSE, DWORD(qEnvironmentVariableIntValue("JRC_WORKBENCH_OWNER_PID"))) : nullptr, CloseHandle);
#endif
    Uint64 workbenchTelemetryAt = 0;
    const bool workbenchLiveRate = sharedViewer && LiJavaRemoteRateSupported();
    if (workbenchLiveRate) workbenchChannel.setRateLimit(m_StreamConfig.bitrate);
    auto workbenchRate = StreamPolicy::workerRate(workbenchLiveRate,m_StreamConfig.bitrate,LiJavaRemoteMinimumRate());
#ifdef JRC_WORKBENCH_VERIFICATION
    const bool workbenchLoopback = qEnvironmentVariableIsSet("JRC_WORKBENCH_VERIFY_LOOPBACK") &&
        m_Computer->activeAddress.toString() == QStringLiteral("127.0.0.1:54989");
    const Uint64 fixtureStart = SDL_GetTicks64();
#endif
    if(sharedViewer) {
        // A hidden decoder window still needs one initialization event; parent views own all presentation and input.
        SDL_Event shown{};shown.type=SDL_WINDOWEVENT;shown.window.windowID=SDL_GetWindowID(m_Window);shown.window.event=SDL_WINDOWEVENT_SHOWN;
        SDL_PushEvent(&shown);
    }

    // Now that we're about to stream, any SDL_QUIT event is expected""")
    replace("streaming/session.cpp", "                m_InputHandler->notifyFocusLost();", """                m_InputHandler->setCaptureActive(false);
                m_InputHandler->releaseMouseButtons();
                if (workbenchChoosingScreen) setWorkbenchScreenChoice(false);
                m_InputHandler->notifyFocusLost();""")
    replace("streaming/session.cpp", "                m_InputHandler->notifyFocusGained();", """                m_InputHandler->notifyFocusGained();
                m_InputHandler->setCaptureActive(workbenchControl);""")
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
            } else if (workbenchControl && (SDL_GetWindowFlags(m_Window) & SDL_WINDOW_INPUT_FOCUS)) {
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
                if (workbenchControl && event.type == SDL_KEYDOWN && !event.key.repeat && m_WorkbenchMediaRendered.load()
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
            } else if (workbenchControl && (SDL_GetWindowFlags(m_Window) & SDL_WINDOW_INPUT_FOCUS)) {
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
            } else if (workbenchControl && (SDL_GetWindowFlags(m_Window) & SDL_WINDOW_INPUT_FOCUS)) m_InputHandler->handleMouseButtonEvent(&event.button);""")
    for method, field in [("handleMouseMotionEvent", "motion"),
                          ("handleMouseWheelEvent", "wheel"), ("handleTouchFingerEvent", "tfinger")]:
        replace("streaming/session.cpp", f"            m_InputHandler->{method}(&event.{field});",
                f"            if (workbenchControl && (SDL_GetWindowFlags(m_Window) & SDL_WINDOW_INPUT_FOCUS)) m_InputHandler->{method}(&event.{field});")
    for method, field in [("handleControllerAxisEvent", "caxis"), ("handleControllerButtonEvent", "cbutton"),
                          ("handleControllerSensorEvent", "csensor"), ("handleControllerTouchpadEvent", "ctouchpad"),
                          ("handleJoystickBatteryEvent", "jbattery"), ("handleControllerDeviceEvent", "cdevice"),
                          ("handleJoystickArrivalEvent", "jdevice")]:
        replace("streaming/session.cpp", f"            m_InputHandler->{method}(&event.{field});\n", "")
    replace("streaming/session.cpp", "    // Raise any keys that are still down\n    m_InputHandler->raiseAllKeys();",
            "    // Release the viewer's held keys and mouse buttons before disconnecting.\n    m_InputHandler->raiseAllKeys();\n    m_InputHandler->releaseMouseButtons();")
    pending[app / "streaming/session.cpp"] = content("streaming/session.cpp").replace(
        "m_InputHandler->setCaptureActive(workbenchControl);", "m_InputHandler->setCaptureActive(!sharedViewer && workbenchControl);")
    replace("streaming/session.cpp", "    SDL_Event event;\n    for (;;) {", """#ifdef JRC_WORKBENCH_VERIFICATION
    WorkbenchInputProbe inputProbe(m_WorkbenchMode &&
            m_Computer->activeAddress.toString() == QStringLiteral("127.0.0.1:54989") &&
            qEnvironmentVariableIsSet("JRC_WORKBENCH_VERIFY_INPUT"));
#endif
    SDL_Event event;
    for (;;) {
        if (managedViewer) {
#ifdef Q_OS_WIN
            if (sharedViewer && (!workbenchOwner || WaitForSingleObject(workbenchOwner.get(), 0) != WAIT_TIMEOUT))
                goto DispatchDeferredCleanup;
#endif
            const auto command = workbenchChannel.take();
            if (command & WorkbenchChannel::Close) goto DispatchDeferredCleanup;
            if (command & WorkbenchChannel::Watch) setWorkbenchControl(false);
            if (command & WorkbenchChannel::Control) setWorkbenchControl(true);
            if (workbenchControl && (command & WorkbenchChannel::PrivacyOn)) LiSendJavaRemotePrivacyRequest(1);
            if (workbenchControl && (command & WorkbenchChannel::PrivacyOff)) LiSendJavaRemotePrivacyRequest(0);
            WorkbenchChannel::Input input;
            while(workbenchChannel.takeInput(input))sharedInput.accept(input,workbenchControl && m_WorkbenchMediaRendered.load());
            if (command & WorkbenchChannel::Minimize) SDL_MinimizeWindow(m_Window);
            if (command & WorkbenchChannel::Restore) {
                SDL_RestoreWindow(m_Window);
                SDL_RaiseWindow(m_Window);
            }
            workbenchChannel.publish(workbenchControl, SDL_GetWindowFlags(m_Window) & SDL_WINDOW_MINIMIZED,
                                     m_WorkbenchMediaRendered.load(), m_WorkbenchNetworkInterrupted.load(),
                                     m_WorkbenchHostDisplaySwitched.load(), 1);
            if (SDL_GetTicks64() - workbenchTelemetryAt >= 250) {
                workbenchTelemetryAt = SDL_GetTicks64();
                // The initial message can arrive before the host has entered RUNNING.
                if (workbenchControl && workbenchTelemetryAt - workbenchModeAt >= 3000) {
                    LiSendJavaRemoteMode(1);
                    workbenchModeAt = workbenchTelemetryAt;
                }
                uint32_t rtt = 0, jitter = 0;
                const bool measured = LiGetEstimatedRttInfo(&rtt, &jitter);
                RTP_VIDEO_STATS statistics{};
                LiGetRTPVideoStats(&statistics);
                workbenchChannel.telemetry(measured ? int(rtt) : -1, measured ? int(jitter) : -1,
                                           statistics.packetCountVideo, statistics.packetCountFecFailed, statistics.packetCountFecRecovered);
                auto report = LiJavaRemoteLossReport();
#ifdef JRC_WORKBENCH_VERIFICATION
                // Drive the real control path with one simulated bad interval, then healthy intervals.
                if (workbenchLoopback && !qEnvironmentVariableIsSet("JRC_WORKBENCH_VERIFY_PACKET_LOSS") &&
                        !qEnvironmentVariableIsSet("JRC_WORKBENCH_VERIFY_CLEAN")) {
                    const auto interval = uint32_t((workbenchTelemetryAt - fixtureStart) / 3000);
                    report = (interval << 8) | (interval == 3 ? 12 : 0);
                }
#endif
                const int next = workbenchRate.update(workbenchTelemetryAt, workbenchLiveRate ? workbenchChannel.takeRate() : 0,
                    report, measured ? int(rtt) : -1, measured ? int(jitter) : -1,
                    statistics.packetCountVideo, statistics.packetCountFecRecovered, statistics.packetCountFecFailed);
                if (workbenchLiveRate && next && LiSendJavaRemoteRate(uint16_t(next)) == 0)
                    workbenchRate.markSent(workbenchTelemetryAt);
                workbenchChannel.rateTelemetry(workbenchRate.automatic(), workbenchRate.loss(workbenchTelemetryAt),
                    workbenchRate.ratio(), workbenchRate.congested(workbenchTelemetryAt), workbenchRate.sentAdaptiveRatio());
            }
        }
        if (workbenchPickHintUntil.time_since_epoch().count() &&
                std::chrono::steady_clock::now() >= workbenchPickHintUntil) {
            workbenchPickHintUntil = {};
            showWorkbenchViewerTitle();
        }
#ifdef JRC_WORKBENCH_VERIFICATION
        inputProbe.advance(m_Window, workbenchControl, m_WorkbenchMediaRendered.load());
#endif""")
    replace("streaming/session.cpp", "if (!SDL_WaitEventTimeout(&event, 1000))", "if (!SDL_WaitEventTimeout(&event, sharedViewer ? 5 : managedViewer ? 25 : 1000))")
    replace("streaming/session.cpp", "DispatchDeferredCleanup:\n", """DispatchDeferredCleanup:
    if (managedViewer) workbenchChannel.publish(workbenchControl, false, m_WorkbenchMediaRendered.load(),
            m_WorkbenchNetworkInterrupted.load(), m_WorkbenchHostDisplaySwitched.load(), 2);
    if (managedViewer) workbenchChannel.setNativeWindow(0);
    sharedInput.release();
""")
    replace("streaming/session.cpp", "        switch (event.type) {\n        case SDL_QUIT:", """#ifdef JRC_WORKBENCH_VERIFICATION
        if (inputProbe.consumeEcho(m_Window, event)) continue;
#endif
        switch (event.type) {
        case SDL_QUIT:""")

    replace("gui/StreamSegue.qml", "    property bool quitAfter : false", """    property bool quitAfter : false
    property var workbenchPreparationFailed
    property var workbenchCancelled
    property bool workbenchStarting: false""")
    replace("gui/CliStartStreamSegue.qml", "    function onSessionCreated(appName, session) {", """    function onSessionCreated(appName, session) {
        if (managedViewer) {
            session.workbenchMode = true
            session.workbenchInitialControl = workbenchInitialControl
        }""")
    replace("gui/CliStartStreamSegue.qml", "    function onLaunchFailed(message) {", """    function onLaunchFailed(message) {
        if (managedViewer) {
            console.error(message)
            Qt.exit(1)
            return
        }""")
    replace("gui/CliStartStreamSegue.qml", "    function onAppQuitRequired(appName) {", """    function onAppQuitRequired(appName) {
        if (managedViewer) {
            console.error("The host is running another app")
            Qt.exit(1)
            return
        }""")
    replace("gui/StreamSegue.qml", "    function sessionFinished(portTestResult)\n    {", """    function sessionFinished(portTestResult)
    {
        if (managedViewer) {
            Qt.exit(streamSegueErrorDialog.text ? 1 : 0)
            return
        }""")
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
    # A checkout or a concurrent edit may have a timestamp older than a
    # previously generated qmlcache object. Stamp the staged files on copy
    # so resources, cached bindings and native headers are always in sync.
    shutil.copytree(INTEGRATION / "ui", workbench, dirs_exist_ok=True, copy_function=shutil.copyfile)
    shutil.copyfile(INTEGRATION.parent / "sunshine-managed/desktop-services/jrc_clipboard.hpp",
                    workbench / "jrc_clipboard.hpp")
    # Keep the two native clients on exactly the same, portable rate controller.
    shutil.copyfile(INTEGRATION.parent / "moonlight-ipad/JavaRemoteStreamRate.inc",
                    workbench / "JavaRemoteStreamRate.inc")
    shutil.copyfile(INTEGRATION.parent / "moonlight-ipad/JavaRemoteTransferPacing.h",
                    workbench / "JavaRemoteTransferPacing.h")
    clip = workbench / "ClipboardExchange.hpp"
    clip.write_text(clip.read_text(encoding="utf-8").replace(
        '"../../moonlight-ipad/JavaRemoteTransferPacing.h"', '"JavaRemoteTransferPacing.h"'), encoding="utf-8", newline="\n")
    policy = workbench / "StreamPolicy.hpp"
    policy.write_text(policy.read_text(encoding="utf-8").replace(
        '"../../moonlight-ipad/JavaRemoteStreamRate.inc"', '"JavaRemoteStreamRate.inc"'), encoding="utf-8", newline="\n")
    shutil.copyfile(ROOT / "packaging/assets/app-icon.png", workbench / "app-icon.png")
    shutil.copyfile(ROOT / "packaging/assets/JavaRemote.ico", workbench / "JavaRemote.ico")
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
