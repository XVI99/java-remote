pragma ComponentBehavior: Bound

import QtQuick
import QtQuick.Controls.Basic
import QtQuick.Layouts
import QtQuick.Window
import QtCore
import QtQml.Models
import ComputerModel 1.0
import ComputerManager 1.0
import StreamingPreferences 1.0
import JavaRemoteLocal 1.0

Rectangle {
    id: workbench
    objectName: "JavaRemoteWorkbench"
    color: uiTheme.background

    readonly property bool dark: uiTheme.dark
    readonly property bool compact: width < 930 || height < 600
    readonly property bool inProgress: connecting || reconnecting || (pairingId !== "" && pairingDesktop)
    readonly property bool canStart: hasDevice && !!selection.online && !inProgress && !filePairSerial
    readonly property bool hasDevice: selection.accountId !== undefined
    readonly property var accountDevices: access.state.accountDevices || []
    readonly property bool localUnavailable: !!access.state.loggedIn && access.state.outgoing === false
    readonly property bool hostUnavailable: !!selection.accountId && !!selection.verified && selection.host === false
    readonly property bool localOnline: !!access.state.online
    readonly property bool starting: !!access.state.starting
    readonly property bool syncing: access.state.syncing === undefined ? initialSync.running : !!access.state.syncing
    readonly property bool checkingPeer: hasDevice && !selection.verified && (starting || syncing)
    // Cached peers are unverified on launch. Do not report them offline before the first sync.
    Timer {
        id: initialSync
        interval: 6000
        running: access.state.syncing === undefined && !!access.state.loggedIn && !workbench.localUnavailable
    }

    readonly property alias accountAccess: access
    readonly property var updateInfo: access.state.update || ({})
    readonly property bool updateAvailable: !!updateInfo.digest && !updateInfo.installed && !updateInfo.busy
    readonly property bool updateActiveSession: inProgress || remoteSession.running || remoteSession.connected
        || !!access.state.receivingStream || transfers.pendingCount > 0 || !!filePairSerial
        || !!(access.state.superScreen && (access.state.superScreen.busy || access.state.superScreen.active))
    property bool restartWhenInstalled: false
    property string updateNotice: ""
    function restartUpdatedApp() {
        restartWhenInstalled = false
        if (updateActiveSession) {
            updateNotice = "新版已就绪。请在结束远控和文件传输后点击重启。"
            return
        }
        if (!access.restartAfterUpdate()) updateNotice = "请从托盘退出，再打开已更新的 EXE。"
    }
    function checkForUpdate() {
        updateNotice = ""
        if (!access.request({command:"check-update"})) updateNotice = "暂时无法检查更新，请重试。"
    }
    property string selectedId: ""
    property var selection: ({})
    property string notice: ""
    property string pairingId: ""
    property bool pairingDesktop: false
    property string filePairSerial: ""
    property string pairingCode: ""
    property string pairingCertificate: ""
    property string pairingAddress: ""
    property double pairingDeadline: 0
    Timer {
        interval: 250
        repeat: true
        running: workbench.pairingId !== ""
        onTriggered: workbench.advancePairing()
    }
    property bool adding: false
    property bool connecting: false
    property bool resumeIntent: false
    readonly property bool reconnecting: recovery.active && !remoteSession.connected
    property bool cancelled: false
    property bool pollingDevices: false
    property string recoveryDevice: ""
    property string recoveryCertificate: ""
    property bool controlMode: true
    property double connectedAt: 0
    property string activeHostName: ""
    property string activeAddress: ""
    property string activeNativeId: ""
    property string activeAccountId: ""

    Settings { id: qualitySettingsStore; category: "WorkbenchQuality"; property bool automatic: true }
    Settings {
        id: appearance
        objectName: "workbenchAppearance"
        category: "Workbench"
        property bool followSystem: false
        property bool solidSurfaces: false
        property int networkTransparency: 34
        property bool forwardSystemKeys: true
        property bool showLocalCursor: false
        property bool reducedMotion: false
        property bool highContrast: false
        property real textScale: 1
    }

    WorkbenchTheme {
        id: uiTheme
        followSystem: appearance.followSystem
        textScale: appearance.textScale
        reduceTransparency: appearance.solidSurfaces
        reduceMotion: appearance.reducedMotion
        increaseContrast: appearance.highContrast
    }

    ComputerModel { id: computers }
    LocalAccess { id: access; objectName: "workbenchAccount" }
    TransferWindow {
        id: transfers
        theme: uiTheme
        access: workbench.accountAccess
        devices: workbench.accountDevices.filter(device => device.files !== false || device.tabletFiles === true)
        onPairForBrowsing: token => workbench.pairForBrowsing(token)
    }
    Connections {
        target: access
        function onChanged() {
            if (workbench.restartWhenInstalled && workbench.updateInfo.installed)
                Qt.callLater(workbench.restartUpdatedApp)
            if (!access.state.loggedIn || (!workbench.updateInfo.busy && !workbench.updateInfo.installed && !access.busy))
                workbench.restartWhenInstalled = false
            if (updateSheet.visible && workbench.updateAvailable && !updateSheet.digest)
                updateSheet.digest = workbench.updateInfo.digest
            const wasOnline = !!workbench.selection.online
            workbench.refreshSelection()
            if (!wasOnline && workbench.selection.online) recovery.networkAvailable()
            if (workbench.adding && !access.busy) {
                workbench.adding=false
                workbench.notice=access.state.message || ""
                if(access.state.ok) { hostField.clear(); addSheet.close() }
            }
            if (!access.state.loggedIn) {
                transfers.close()
                if (workbench.filePairSerial) workbench.finishPairing("账号已退出。")
                localAccessSheet.close()
                addSheet.close()
                removeSheet.close()
                if (workbench.inProgress || remoteSession.running) workbench.cancelPendingConnection()
            }
            if (workbench.pairingCode && !workbench.pairingNativeStarted && !access.busy && access.state.ok === false)
                workbench.finishPairing(access.state.message || "设备验证失败。")
            workbench.discoverAccountDevices()
        }
    }
    property bool pairingNativeStarted: false
    property var discoveredAddresses: ({})
    Timer { interval: 5000; repeat: true; running: !!access.state.loggedIn; onTriggered: workbench.discoverAccountDevices() }
    Settings { id: clipboardSettings; category: "WorkbenchClipboard"; property bool enabled: true }
    PeerServices {
        id: peerServices
        clipboardEnabled: clipboardSettings.enabled
        onChanged: if (clipboardSettings.enabled !== clipboardEnabled) clipboardSettings.enabled = clipboardEnabled
    }
    readonly property string streamAddress: remoteSession.connected && !cancelled ? activeAddress.split(":")[0] : ""
    // Reserve bandwidth while negotiating a new stream, switching displays
    // or briefly waiting for the peer. Only a live control session can paste.
    readonly property string protectedAddress: !cancelled && (connecting || remoteSession.running ||
                remoteSession.connected || (reconnecting && recoveryGrace.running)) ? activeAddress.split(":")[0] : ""
    onProtectedAddressChanged: Qt.callLater(workbench.updateTransferContext)
    Timer { id: recoveryGrace; interval: 12000 }
    function updateTransferContext() {
        const live = streamAddress !== ""
        const stats = remoteSession.metrics
        const congested = stats.congested || stats.loss >= 2
                          || (stats.adaptive && stats.ratePermille > 0 && stats.ratePermille < 850)
        const pressured = protectedAddress !== "" && (!live || congested)
        access.setTransferContext(protectedAddress, live && remoteSession.mayControl, pressured)
        const limit = remoteSession.liveBitrateLimit
        const actual = limit > 0 ? Math.round(limit * (stats.ratePermille || 1000) / 1000) : 0
        peerServices.setTransferPressure(live && congested, stats.loss >= 3 || (stats.adaptive
                                         && stats.ratePermille > 0 && stats.ratePermille < 600), actual)
    }
    Timer {
        interval: 1000
        repeat: true
        running: protectedAddress !== ""
        onTriggered: workbench.updateTransferContext()
    }
    RemoteWorkspace {
        id: remoteWorkspace
        objectName: "workbenchRemoteWorkspace"
        onLastWindowClosed: workbench.cancelPendingConnection()
    }
    Connections {
        target: peerServices
        function onChanged() {
            if (remoteWorkspace.active) remoteWorkspace.setDisplays(peerServices.displays)
            remoteSession.observeVideo(peerServices.liveFormat.actualFps,peerServices.liveFormat.budgetKbps)
        }
        function onFormatApplied(height, fps) {
            StreamingPreferences.height = height
            StreamingPreferences.width = height * 16 / 9
            StreamingPreferences.fps = fps
            if (qualitySettingsStore.automatic)
                StreamingPreferences.bitrateKbps = StreamingPreferences.getDefaultBitrate(
                    StreamingPreferences.width,height,fps,StreamingPreferences.enableYUV444)
            StreamingPreferences.save()
        }
    }
    RemoteSession {
        id: remoteSession
        desiredScreen: remoteWorkspace.desiredScreen
        // Changing the negotiated capture would end the current privacy lease.
        // Never release it implicitly, even when a second window is closed.
        protectScreen: {
            const status = peerServices.privacy
            return !!status.stale || (status.authorized && status.phase === "unknown")
                    || ["on","starting","stopping"].indexOf(status.phase) >= 0
        }
        automatic: qualitySettingsStore.automatic
        objectName: "workbenchRemoteSession"
        onConnectionStarted: {
            recoveryGrace.stop()
            remoteWorkspace.begin(controlMode)
            peerServices.start(ComputerManager,workbench.activeNativeId,mayControl)
            workbench.connectedAt = Date.now()
            workbench.notice = ""
        }
        onChanged: {
            peerServices.setControl(mayControl)
            if (connected) workbench.controlMode = requestedControl
            workbench.updateTransferContext()
        }
        onSessionEnded: (rendered, interrupted, displaySwitched, error) => {
            remoteWorkspace.clear()
            peerServices.stop()
            workbench.desktopFinished(rendered, interrupted, displaySwitched, error)
        }
    }
    Connections {
        target: remoteSession
        function onShowRequested() { remoteWorkspace.showActive() }
        function onMinimizeRequested() { remoteWorkspace.minimizeAll() }
    }
    Instantiator {
        id: viewers
        model: remoteWorkspace
        delegate: RemoteViewer {
            required property DisplayGroup displayGroup
            group: displayGroup
            workspace: remoteWorkspace
            session: remoteSession
            qualitySettings: qualitySettingsStore
            appearanceSettings: appearance
            services: peerServices
            transferWindow: transfers
            peerAddress: workbench.streamAddress
            peerId: workbench.activeAccountId
            theme: uiTheme
            hostName: workbench.activeHostName || "远程电脑"
            connectedAt: workbench.connectedAt
        }
    }

    WorkbenchTray {
        id: tray
        objectName: "workbenchTray"
        sessionAvailable: remoteSession.connected
        online: workbench.localOnline
        serviceUnavailable: !!access.state.helperUnavailable
        onRetryRequested: access.retryNow()
        onResumed: {
            access.refreshAfterWake()
            workbench.discoveredAddresses = ({})
            workbench.discoverAccountDevices()
            recovery.networkAvailable()
        }
        onShowSession: remoteWorkspace.showActive()
        onExitRequested: workbench.quitApplication()
    }

    Component.onCompleted: {
        tray.attach(workbench.Window.window)
        computers.initialize(ComputerManager)
        access.initialize()
        refreshSelection()
    }

    StackView.onActivated: {
        tray.attach(workbench.Window.window)
        if (workbench.Window.window) workbench.Window.window.title = "giantsRemote · 工作台"
        toolBar.visible = false
        if (!pollingDevices) {
            ComputerManager.startPolling()
            pollingDevices = true
        }
    }

    StackView.onDeactivated: stopDevicePolling()
    Component.onDestruction: stopDevicePolling()

    function stopDevicePolling() {
        if (!pollingDevices) return
        ComputerManager.stopPollingAsync()
        pollingDevices = false
    }

    function requestAppClose() {
        if (exitSheet.visible) return
        tray.attach(workbench.Window.window)
        if (!tray.hideToTray()) exitSheet.open()
    }

    function quitApplication() {
        const window = workbench.Window.window
        if (!window || window.workbenchExitApproved) return
        recovery.cancel()
        window.workbenchExitApproved = true
        window.close()
        Qt.quit()
    }

    Keys.onEscapePressed: event => {
        if (!reconnecting && !connecting && !pairingDesktop) {
            event.accepted = false
            return
        }
        cancelPendingConnection()
    }

    function accountDevice(peer) {
        const native = peer.host === false ? {} : computers.workbenchDeviceAtAddress(peer.address,peer.port,peer.certificate || "")
        return Object.assign({},native,{accountId:peer.id,name:peer.name,peerAddress:peer.address,peerCertificate:peer.certificate || "",
            host:peer.host !== false, tabletFiles:peer.tabletFiles === true, verified:!!peer.online && !localUnavailable,
            address:peer.address+":"+peer.port, online:!!peer.online && peer.host !== false && !localUnavailable,
            certificateChanged:!!native.paired && native.certificate !== peer.certificate,
            paired:!!native.paired&&native.certificate===peer.certificate})
    }
    function refreshSelection() {
        const peer = accountDevices.find(device => device.id === selectedId) || accountDevices[0]
        if(!access.state.loggedIn || !peer) {selection={};selectedId="";return}
        selection = accountDevice(peer)
        selectedId = peer.id
    }

    function discoverAccountDevices() {
        if(!access.state.loggedIn || localUnavailable)return
        const now=Date.now()
        for(const peer of accountDevices) {
            if(!peer.online || peer.host === false || now-(discoveredAddresses[peer.id] || 0)<15000)continue
            const native=computers.workbenchDeviceAtAddress(peer.address,peer.port,peer.certificate || "")
            if(native.row !== undefined && native.online)continue
            discoveredAddresses[peer.id]=now
            ComputerManager.addNewHostManually(peer.address+":"+peer.port)
        }
    }

    function chooseDevice(id) {
        if (connecting || pairingDesktop) return
        if (reconnecting && id !== selectedId) cancelRecovery()
        selectedId = id
        resumeIntent = false
        notice = ""
        refreshSelection()
    }

    function hostAddress(input) {
        const address = input.trim()
        if (!/^100\.(?:0|[1-9]\d{0,2})\.(?:0|[1-9]\d{0,2})\.(?:0|[1-9]\d{0,2})$/.test(address)) return ""
        const octets = address.split(".").map(Number)
        return octets[1] >= 64 && octets[1] <= 127 && octets[2] <= 255 && octets[3] <= 255 ? address : ""
    }

    function addDevice() {
        const address = hostAddress(hostField.text)
        if (address === "") {
            notice = "只需输入另一台电脑的 Tailscale IPv4 地址，端口由对方自动提供。"
            hostField.forceActiveFocus()
            return
        }
        if (adding) return
        adding = true
        notice = "正在检测设备…"
        if (!access.request({command:"account-add",address:address})) {
            adding = false
            notice = "本机连接服务暂时不可用，请重试。"
        }
    }

    function finishPairing(message, verified = false) {
        const token = filePairSerial
        const startDesktop = pairingDesktop && verified && !token
        pairingId = ""
        pairingDesktop = false
        filePairSerial = ""
        pairingCode = ""
        pairingNativeStarted = false
        pairingCertificate = ""
        pairingAddress = ""
        if (token) {
            transfers.finishFilePairing(token, verified ? "" : message || "已取消打开远端目录。")
            return
        }
        notice = message
        if (startDesktop) launchDesktop(false)
    }

    function connectToSelected(control) {
        if (connecting || reconnecting || pairingId || !hasDevice || !selection.online) return
        controlMode = control
        pairingDesktop = true
        pairingCertificate = selection.peerCertificate
        pairingAddress = selection.address
        pairingDeadline = Date.now() + 15000
        pairingId = selectedId
        notice = "正在等待对方串流服务…"
        discoverAccountDevices()
        advancePairing()
    }

    // A signed, online peer may explicitly request its first certificate
    // pairing. The file window owns this intent independently of the sidebar.
    function pairForBrowsing(token) {
        if (!transfers.awaitingPairing(token)) return
        if (filePairSerial && !transfers.awaitingPairing(filePairSerial) && !pairingNativeStarted)
            finishPairing("接收设备已切换。")
        if (pairingId || connecting || reconnecting || remoteSession.running || remoteSession.connected) {
            transfers.finishFilePairing(token, "连接或验证正在进行，请稍后刷新远端目录。仍可发送到接收目录。")
            return
        }
        const peer = transfers.target
        if (!access.state.loggedIn || localUnavailable || !peer || peer.host === false || !peer.online ||
                peer.tabletFiles === true || !peer.id || !hostAddress(peer.address || "") ||
                !/^[a-f0-9]{64}$/i.test(peer.certificate || "") || !(peer.port > 0 && peer.port <= 65535)) {
            transfers.finishFilePairing(token, "对方设备服务尚未就绪，请稍后刷新。仍可发送到接收目录。")
            return
        }
        pairingDesktop = false
        filePairSerial = token
        pairingCertificate = peer.certificate
        pairingAddress = peer.address + ":" + peer.port
        pairingDeadline = Date.now() + 15000
        pairingId = peer.id
        discoverAccountDevices()
        advancePairing()
    }

    function advancePairing(confirmed = false) {
        if (!pairingId) return
        if (filePairSerial && pairingNativeStarted && Date.now() < pairingDeadline) return
        let device
        if (filePairSerial) {
            if (!transfers.awaitingPairing(filePairSerial) || remoteSession.running || remoteSession.connected) {
                finishPairing("传输设备或连接状态已变化，请刷新目录。")
                return
            }
            device = accountDevice(transfers.target)
        } else {
            refreshSelection()
            device = selection
        }
        if (!access.state.loggedIn || pairingId !== device.accountId || device.peerCertificate !== pairingCertificate ||
                pairingAddress !== device.address || !device.online || (filePairSerial && device.certificateChanged)) {
            finishPairing("设备已离线或身份发生变化，请重新选择设备。")
            return
        }
        if (Date.now() >= pairingDeadline) {
            finishPairing(filePairSerial ? "验证设备超时，请刷新远端目录。仍可发送到接收目录。"
                                      : pairingCode ? "设备验证超时，请检查对方应用状态。"
                                      : "账号已验证，但串流服务未响应。请检查对方应用和防火墙。")
            return
        }
        if (confirmed && !device.paired) {
            finishPairing("尚未确认设备证书，请重新验证。")
            return
        }
        if (device.row === undefined || pairingNativeStarted) return
        if (filePairSerial && !pairingCode && (device.hasCertificate || device.paired)) {
            finishPairing("设备的配对记录不一致，请检查远控连接。")
            return
        }
        if (device.paired) {
            finishPairing("", true)
            return
        }
        if (access.busy) return
        if (!pairingCode) {
            pairingCode = computers.generatePinString()
            pairingDeadline = Date.now() + 30000
            if (!filePairSerial) notice = "正在验证账号并连接设备…"
            if (!access.request({command:"pair-peer",address:device.peerAddress,pin:pairingCode}))
                finishPairing("本机连接服务暂时不可用，请重试。")
            return
        }
        const ready = access.state.readyPair || {}
        if (ready.address !== device.peerAddress || ready.pin !== pairingCode) return
        if (ready.serverCertificate !== pairingCertificate) {
            finishPairing("对方证书已更新，请重新选择设备。")
            return
        }
        pairingNativeStarted = true
        computers.pairAccountComputer(device.row,ready.pin,ready.serverCertificate)
        access.request({command:"pair-consumed"})
    }

    function launchDesktop(automatic) {
        if (!hasDevice || selection.row === undefined || connecting || (!automatic && (!selection.online || !selection.paired))) return false
        if (!automatic) {
            recovery.cancel()
            recoveryDevice = selectedId
            recoveryCertificate = selection.peerCertificate
        }
        cancelled = false
        connecting = true
        notice = "正在读取桌面…"
        connectedAt = 0
        activeHostName=selection.name
        activeAddress=selection.address
        activeNativeId=selection.id
        activeAccountId=selection.accountId
        if (!remoteSession.start(selection.id, controlMode, automatic)) {
            connecting = false
            notice = "无法打开远控窗口，请稍后重试。"
            if (reconnecting) recovery.waitForHost(false)
            return false
        }
        return true
    }

    function desktopFinished(rendered, interrupted, displaySwitched, error) {
        connecting = false
        if (rendered) resumeIntent = true
        if (cancelled) {
            cancelRecovery()
            return
        }
        if (interrupted || (recovery.active && !rendered && error !== "")) {
            notice = "连接中断，正在等待原设备恢复上线。"
            const stable = connectedAt > 0 && Date.now() - connectedAt >= 20000
            if (rendered) recoveryGrace.restart()
            recovery.waitForHost(rendered && (displaySwitched || stable))
            return
        }
        recovery.cancel()
        notice = error !== "" ? error : "会话已断开，可以重新连接。"
    }

    function cancelPendingConnection() {
        if (pairingId) finishPairing("")
        cancelled = true
        cancelRecovery()
        remoteSession.stop()
        if (!remoteSession.running) connecting = false
    }

    function cancelRecovery() {
        recoveryGrace.stop()
        remoteSession.discardRateHistory()
        recovery.cancel()
        notice = "已停止连接。"
    }

    function canRecover(token) {
        if (!recovery.accepts(token) || connecting || cancelled) return false
        refreshSelection()
        // A temporarily unavailable device stays in the account cache. Never
        // substitute the first device or follow a new identity during a retry.
        if (!access.state.loggedIn || !hasDevice || selection.accountId !== recoveryDevice ||
                (selection.peerCertificate && selection.peerCertificate !== recoveryCertificate) ||
                (selection.id && selection.id !== activeNativeId)) {
            cancelRecovery()
            notice = "设备或登录信息已变化，请重新选择设备。"
            return false
        }
        if (!selection.online || !selection.id || !selection.peerCertificate || !selection.paired) {
            if (selection.online && selection.id && !selection.paired) {
                cancelRecovery()
                notice = "此设备需要重新配对。"
            } else {
                recovery.defer(token)
            }
            return false
        }
        return true
    }

    RecoveryClock {
        id: recovery
        objectName: "workbenchRecovery"
        onExpired: workbench.notice = "自动恢复已暂停。请确认设备在线后重新连接。"
        onProbe: token => {
            if (workbench.canRecover(token) &&
                    !computers.probeWorkbenchRecovery(workbench.selection.id, token))
                recovery.defer(token)
        }
    }

    Connections {
        target: computers
        function onWorkbenchRecoveryProbed(id, generation, result, runningApp) {
            if (!workbench.canRecover(generation)) return
            if (result === ComputerModel.PairingInvalid || id !== workbench.activeNativeId) {
                workbench.cancelRecovery()
                workbench.notice = "此设备需要重新配对。"
            } else if (result === ComputerModel.HostReady) {
                if (recovery.claim(generation)) workbench.launchDesktop(true)
            } else {
                recovery.defer(generation)
            }
        }
        function onRowsInserted() { workbench.refreshSelection() }
        function onRowsRemoved() { workbench.refreshSelection() }
        function onModelReset() { workbench.refreshSelection() }
        function onDataChanged() { workbench.refreshSelection() }
        function onPairingCompleted(error) {
            if (!workbench.pairingId || !workbench.pairingNativeStarted) return
            if (error) workbench.finishPairing("连接验证未完成，请重试。")
            else {
                workbench.pairingNativeStarted = false
                workbench.advancePairing(true)
            }
        }
    }

    Connections {
        target: ComputerManager
        function onComputerAddCompleted(success) {
            workbench.refreshSelection()
        }
    }

    component Heading: Text {
        color: uiTheme.label
        font.weight: Font.DemiBold
        font.pixelSize: uiTheme.titleSize
        textFormat: Text.PlainText
        Accessible.role: Accessible.Heading
    }

    component Note: Text {
        color: uiTheme.secondaryLabel
        font.pixelSize: uiTheme.bodySize
        textFormat: Text.PlainText
        wrapMode: Text.Wrap
    }

    component Rule: Rectangle {
        Layout.fillWidth: true
        implicitHeight: 1
        color: uiTheme.separator
    }

    component Sheet: JRDialog {
        theme: uiTheme
        backdrop: workspace
    }

    component DetailLine: RowLayout {
        id: line
        required property string title
        required property string value
        required property url symbol
        Layout.fillWidth: true
        Layout.minimumHeight: uiTheme.rowHeight
        spacing: uiTheme.space12
        JRIcon {
            theme: uiTheme
            source: line.symbol
            size: uiTheme.iconSize
            color: uiTheme.secondaryLabel
        }
        Note { text: line.title; color: uiTheme.label }
        TextEdit {
            Layout.fillWidth: true
            text: line.value
            color: uiTheme.secondaryLabel
            font.pixelSize: uiTheme.bodySize
            textFormat: TextEdit.PlainText
            wrapMode: TextEdit.Wrap
            horizontalAlignment: TextEdit.AlignRight
            readOnly: true
            selectByMouse: true
            selectedTextColor: uiTheme.label
            selectionColor: uiTheme.selection
            Accessible.name: line.title
        }
    }

    function openAddSheet() {
        if (!adding) notice = ""
        addSheet.open()
    }

    function askToRemove() {
        removeSheet.deviceId = selectedId
        removeSheet.deviceName = selection.name || "此设备"
        removeSheet.open()
    }

    RowLayout {
        id: workspace
        enabled: !!access.state.loggedIn
        visible: enabled
        anchors.fill: parent
        spacing: 0

        JRSidebar {
            Layout.preferredWidth: workbench.compact ? 220 : Math.min(260, uiTheme.sidebarWidth + (appearance.textScale > 1 ? 24 : 0))
            Layout.fillHeight: true
            theme: uiTheme
            account: access.state
            devices: workbench.accountDevices
            selectedId: workbench.selectedId
            checking: workbench.starting || workbench.syncing
            connected: remoteSession.connected
            locked: workbench.connecting || workbench.pairingDesktop
            onOpenAccount: localAccessSheet.open()
            onAddDevice: workbench.openAddSheet()
            onSyncDevices: access.request({command: "detect"})
            onSelectDevice: deviceId => workbench.chooseDevice(deviceId)
        }

        ColumnLayout {
            id: detail
            Layout.fillWidth: true
            Layout.fillHeight: true
            Layout.minimumWidth: 0
            spacing: 0
            readonly property int inset: workbench.compact ? uiTheme.space20 : uiTheme.space40
            readonly property bool shown: workbench.hasDevice || remoteSession.connected
            readonly property bool tablet: !remoteSession.connected && !workbench.inProgress
                && workbench.selection.host === false && workbench.selection.tabletFiles === true
            readonly property bool online: remoteSession.connected || !!workbench.selection.online
                || (tablet && !!workbench.selection.verified)
            readonly property string stateLabel: remoteSession.connected ? "已连接"
                : workbench.reconnecting ? "正在恢复连接"
                : workbench.inProgress ? "正在连接"
                : workbench.localUnavailable ? "等待网络"
                : tablet && online ? "在线，可传文件"
                : workbench.hostUnavailable ? "账号在线，暂不可控"
                : !shown ? "尚未添加设备"
                : workbench.checkingPeer ? "正在验证"
                : online ? "在线，可连接" : "离线"

            JRToolBar {
                theme: uiTheme
                Layout.fillWidth: true
                leftPadding: uiTheme.space20
                rightPadding: uiTheme.space12
                contentItem: RowLayout {
                    spacing: uiTheme.space8
                    Heading { Layout.fillWidth: true; text: "远程桌面" }
                    JRButton {
                        objectName: "workbenchUpdate"
                        theme: uiTheme
                        flat: true
                        labelColor: workbench.updateAvailable ? uiTheme.warning : uiTheme.success
                        text: workbench.updateInfo.busy ? "更新 " + (workbench.updateInfo.percent || 0) + "%"
                              : workbench.updateInfo.installed ? "重启生效" : workbench.updateAvailable ? "有新版本"
                              : workbench.updateInfo.checking ? "检查中…" : "更新"
                        onClicked: {
                            workbench.updateNotice = ""
                            updateSheet.digest = workbench.updateInfo.digest || ""
                            updateSheet.open()
                            if (!workbench.updateAvailable && !workbench.updateInfo.busy && !workbench.updateInfo.installed)
                                workbench.checkForUpdate()
                        }
                    }
                    JRButton {
                        objectName: "workbenchOpenTransfers"
                        theme: uiTheme
                        flat: true
                        text: transfers.pendingCount > 0 ? "文件传输 (" + transfers.pendingCount + ")" : "文件传输"
                        icon.source: "qrc:/jrc/icons/clipboard.svg"
                        onClicked: transfers.openFor(remoteSession.connected ? workbench.streamAddress
                                                       : workbench.selection.peerAddress || "", remoteSession.connected ? workbench.activeAccountId : workbench.selectedId)
                    }
                    JRButton {
                        objectName: "workbenchOpenQuality"
                        theme: uiTheme
                        flat: true
                        text: "串流设置"
                        icon.source: "qrc:/jrc/icons/sliders-horizontal.svg"
                        onClicked: {
                            const viewer = viewers.objectAt(0)
                            if (remoteSession.connected && viewer) {
                                remoteWorkspace.showActive()
                                viewer.showQuality()
                            } else qualitySheet.open()
                        }
                    }
                    JRIconButton {
                        theme: uiTheme
                        text: "显示选项"
                        icon.source: "qrc:/jrc/icons/palette.svg"
                        onClicked: displaySheet.open()
                    }
                }
            }

            ScrollView {
                id: detailsScroll
                Layout.fillWidth: true
                Layout.fillHeight: true
                contentWidth: availableWidth
                contentHeight: detailsColumn.implicitHeight + detail.inset * 2
                clip: true
                ScrollBar.horizontal.policy: ScrollBar.AlwaysOff
                ColumnLayout {
                    id: detailsColumn
                    width: Math.min(820, Math.max(0, detailsScroll.availableWidth - detail.inset * 2))
                    x: (detailsScroll.availableWidth - width) / 2
                    y: detail.inset
                    spacing: 0
                    RowLayout {
                        Layout.fillWidth: true
                        spacing: uiTheme.space16
                        Rectangle {
                            Layout.preferredWidth: workbench.compact ? 56 : 68
                            Layout.preferredHeight: Layout.preferredWidth
                            radius: uiTheme.popoverRadius
                            color: uiTheme.selection
                            JRIcon {
                                anchors.centerIn: parent
                                theme: uiTheme
                                source: remoteSession.connected ? "qrc:/jrc/icons/monitor-check.svg"
                                     : detail.shown ? "qrc:/jrc/icons/monitor.svg" : "qrc:/jrc/icons/laptop.svg"
                                color: uiTheme.accentLabel
                                size: uiTheme.deviceIconSize
                            }
                        }
                        ColumnLayout {
                            Layout.fillWidth: true
                            spacing: uiTheme.space4
                            Heading {
                                id: nameLabel
                                Layout.fillWidth: true
                                font.pixelSize: uiTheme.headingSize
                                text: remoteSession.connected ? workbench.activeHostName
                                    : workbench.hasDevice ? workbench.selection.name : "连接另一台电脑"
                                elide: Text.ElideRight
                                HoverHandler { id: nameHover }
                                JRTooltip {
                                    theme: uiTheme
                                    visible: nameLabel.truncated && nameHover.hovered
                                    text: nameLabel.text
                                }
                            }
                            RowLayout {
                                spacing: uiTheme.space8
                                JRStatusIndicator { theme: uiTheme; online: detail.online }
                                Note {
                                    text: detail.stateLabel
                                    color: detail.online ? uiTheme.success : uiTheme.secondaryLabel
                                }
                            }
                        }
                        JRIconButton {
                            objectName: "workbenchRemoveDevice"
                            theme: uiTheme
                            text: "移除设备"
                            icon.source: "qrc:/jrc/icons/trash-2.svg"
                            visible: workbench.hasDevice && !remoteSession.connected
                            enabled: !workbench.inProgress && !access.busy
                            onClicked: workbench.askToRemove()
                        }
                    }

                    Note {
                        objectName: "workbenchAvailability"
                        Layout.fillWidth: true
                        Layout.topMargin: uiTheme.space16
                        visible: text !== ""
                        text: remoteSession.connected ? (remoteSession.minimized ? "远控窗口已最小化。" : "远控窗口已打开。")
                            : workbench.localUnavailable ? (access.state.message || "正在检测 Tailscale…")
                            : detail.tablet ? "请让 giantsRemote 在 iPad 前台运行。可双向传输文件，暂不支持远控 iPad。"
                            : workbench.hostUnavailable ? "对方账号已验证，当前设备没有可用的桌面接收服务。"
                            : workbench.filePairSerial ? "正在连接设备…"
                            : !workbench.hasDevice ? "在另一台电脑上登录同一账号。两台电脑接入同一 Tailscale 网络后，设备会自动同步。"
                            : workbench.inProgress ? ""
                            : workbench.checkingPeer ? "正在验证对方的 giantsRemote 服务…"
                            : !workbench.selection.online ? "暂未收到对方的验证回复。请确认对方已打开 giantsRemote，系统会自动重试。"
                            : ""
                    }
                    Note {
                        Layout.fillWidth: true
                        Layout.topMargin: uiTheme.space12
                        visible: text !== "" && !addSheet.visible
                        text: workbench.notice
                        color: uiTheme.label
                    }

                    ColumnLayout {
                        Layout.topMargin: workbench.compact ? uiTheme.space16 : uiTheme.space32
                        Layout.fillWidth: true
                        spacing: 0
                        Heading {
                            text: detail.shown ? "连接信息" : "本机信息"
                            font.pixelSize: uiTheme.fontSize(15)
                            Layout.bottomMargin: uiTheme.space8
                        }
                        Rule {}
                        DetailLine {
                            title: detail.shown ? "连接地址" : "当前账号"
                            value: remoteSession.connected ? workbench.activeAddress
                                 : detail.tablet ? workbench.selection.peerAddress
                                 : workbench.hasDevice ? workbench.selection.address
                                 : access.state.username || "已登录"
                            symbol: detail.shown ? "qrc:/jrc/icons/link.svg" : "qrc:/jrc/icons/circle-user-round.svg"
                        }
                        Rule {}
                        DetailLine {
                            title: detail.shown ? "身份验证" : "Tailscale"
                            value: !detail.shown ? (access.state.network || "正在检测")
                                 : remoteSession.connected || (detail.tablet && detail.online) ? "已配对"
                                 : !detail.online ? "等待验证"
                                 : workbench.selection.paired ? "账号已验证，设备已配对" : "账号已验证，连接时自动配对"
                            symbol: detail.shown ? "qrc:/jrc/icons/shield-check.svg" : "qrc:/jrc/icons/wifi.svg"
                        }
                        Rule {}
                    }
                    Heading {
                        Layout.topMargin: workbench.compact ? uiTheme.space16 : uiTheme.space32
                        font.pixelSize: uiTheme.fontSize(15)
                        text: detail.tablet ? "文件传输" : detail.shown ? "操作模式" : "通过地址添加"
                    }
                    Note {
                        Layout.fillWidth: true
                        Layout.topMargin: uiTheme.space8
                        text: !detail.shown ? "如果设备没有自动出现，可以输入对方的 Tailscale IPv4 地址。"
                            : detail.tablet ? "选择一个或多个文件后直接发送。也可在文件传输窗口粘贴或拖入文件。"
                            : workbench.controlMode ? "使用本机键盘和鼠标操作远程电脑。"
                            : "仅查看远程屏幕，不发送键盘和鼠标输入。"
                    }
                    GridLayout {
                        id: actions
                        Layout.fillWidth: true
                        Layout.topMargin: uiTheme.space16
                        columns: remoteSession.connected && width < 570 * appearance.textScale ? 1 : 2
                        columnSpacing: uiTheme.space12
                        rowSpacing: uiTheme.space12
                        JRSegmentedControl {
                            theme: uiTheme
                            visible: detail.shown && !detail.tablet
                            enabled: remoteSession.connected || !workbench.inProgress
                            model: ["控制模式", "观看模式"]
                            objectNames: ["workbenchControlMode", "workbenchWatchMode"]
                            currentIndex: workbench.controlMode ? 0 : 1
                            Layout.preferredWidth: Math.round(218 * appearance.textScale)
                            Accessible.name: "操作模式"
                            onActivated: index => {
                                if (remoteSession.connected) remoteSession.setControl(index === 0)
                                else workbench.controlMode = index === 0
                            }
                        }
                        RowLayout {
                            Layout.alignment: detail.shown && !detail.tablet && actions.columns > 1 ? Qt.AlignRight : Qt.AlignLeft
                            spacing: uiTheme.space8
                            JRButton {
                                objectName: "workbenchSendTabletFiles"
                                theme: uiTheme
                                visible: detail.tablet && !workbench.localUnavailable
                                enabled: detail.online && !transfers.picking
                                primary: true
                                text: "发送文件"
                                icon.source: "qrc:/jrc/icons/plus.svg"
                                onClicked: transfers.openFor(workbench.selection.peerAddress, workbench.selectedId, true)
                            }
                            JRButton {
                                objectName: "workbenchStartControl"
                                theme: uiTheme
                                visible: !remoteSession.connected && (!detail.tablet || workbench.localUnavailable)
                                    && (!workbench.canStart || workbench.controlMode)
                                enabled: workbench.inProgress || workbench.localUnavailable || !workbench.hasDevice || workbench.canStart
                                primary: !workbench.inProgress
                                text: workbench.reconnecting ? "取消恢复" : workbench.inProgress ? "取消连接"
                                    : workbench.localUnavailable ? "查看本机状态" : !workbench.hasDevice ? "添加设备"
                                    : workbench.hostUnavailable ? "暂不可控" : workbench.checkingPeer ? "正在验证" : !workbench.selection.online ? "设备离线"
                                    : workbench.resumeIntent ? "重新控制" : "开始控制"
                                icon.source: workbench.inProgress ? "qrc:/jrc/icons/x.svg"
                                    : workbench.localUnavailable ? "qrc:/jrc/icons/info.svg"
                                    : !workbench.hasDevice ? "qrc:/jrc/icons/plus.svg" : "qrc:/jrc/icons/mouse-pointer-2.svg"
                                onClicked: {
                                    if (workbench.inProgress) workbench.cancelPendingConnection()
                                    else if (workbench.localUnavailable) localAccessSheet.open()
                                    else if (!workbench.hasDevice) workbench.openAddSheet()
                                    else workbench.connectToSelected(true)
                                }
                            }
                            JRButton {
                                objectName: "workbenchStartWatching"
                                theme: uiTheme
                                visible: !workbench.controlMode && workbench.canStart
                                primary: true
                                icon.source: "qrc:/jrc/icons/eye.svg"
                                text: workbench.resumeIntent ? "重新观看" : "开始观看"
                                onClicked: workbench.connectToSelected(false)
                            }
                            JRIconButton {
                                objectName: "workbenchMinimizeRemote"
                                theme: uiTheme
                                text: "最小化远控窗口"
                                icon.source: "qrc:/jrc/icons/minimize.svg"
                                visible: remoteSession.connected && !remoteSession.minimized
                                onClicked: remoteSession.minimizeWindow()
                            }
                            JRButton {
                                objectName: "workbenchCloseRemote"
                                theme: uiTheme
                                text: "关闭远控窗口"
                                icon.source: "qrc:/jrc/icons/unplug.svg"
                                visible: remoteSession.connected
                                onClicked: workbench.cancelPendingConnection()
                            }
                            JRButton {
                                objectName: "workbenchShowRemote"
                                theme: uiTheme
                                text: remoteSession.minimized ? "恢复远控窗口" : "显示远控窗口"
                                icon.source: "qrc:/jrc/icons/monitor.svg"
                                visible: remoteSession.connected
                                primary: true
                                onClicked: remoteSession.showWindow()
                            }
                        }
                    }
                    ColumnLayout {
                        visible: !workbench.compact && !detail.tablet
                        Layout.fillWidth: true
                        Layout.topMargin: uiTheme.space40
                        spacing: uiTheme.space12
                        Heading { text: "串流配置"; font.pixelSize: uiTheme.subheadSize }
                        Rule {}
                        RowLayout {
                            id: streamSummary
                            Layout.fillWidth: true
                            Layout.topMargin: uiTheme.space8
                            spacing: uiTheme.space16
                            uniformCellSizes: true
                            Repeater {
                                model: [
                                    { label: "分辨率", value: StreamingPreferences.width + " × " + StreamingPreferences.height, icon: "monitor" },
                                    { label: "帧率", value: StreamingPreferences.fps + " FPS", icon: "activity" },
                                    { label: "码率", value: qualitySettingsStore.automatic ? "网络自适应" :
                                        (StreamingPreferences.bitrateKbps / 1000).toFixed(1) + " Mbps", icon: "gauge" }
                                ]
                                delegate: RowLayout {
                                    id: preset
                                    required property var modelData
                                    Layout.preferredWidth: (detailsColumn.width - 2 * streamSummary.spacing) / 3
                                    Layout.fillWidth: true
                                    spacing: uiTheme.space12
                                    JRIcon {
                                        theme: uiTheme
                                        source: "qrc:/jrc/icons/" + preset.modelData.icon + ".svg"
                                        color: uiTheme.secondaryLabel
                                    }
                                    ColumnLayout {
                                        Layout.fillWidth: true
                                        spacing: uiTheme.space4
                                        Note { text: preset.modelData.label; font.pixelSize: uiTheme.captionSize }
                                        Heading { text: preset.modelData.value; font.pixelSize: uiTheme.subheadSize }
                                    }
                                }
                            }
                        }
                    }
                }
            }
            Rule {}
            RowLayout {
                Layout.fillWidth: true
                Layout.leftMargin: uiTheme.space20
                Layout.rightMargin: uiTheme.space20
                Layout.minimumHeight: uiTheme.controlHeight + uiTheme.space8
                spacing: uiTheme.space8
                JRIcon {
                    theme: uiTheme
                    source: "qrc:/jrc/icons/activity.svg"
                    size: uiTheme.smallIconSize
                    color: uiTheme.secondaryLabel
                }
                Note {
                    Layout.fillWidth: true
                    font.pixelSize: uiTheme.captionSize
                    text: !workbench.compact ? (access.state.network || "正在检查网络") :
                        "请求 " + StreamingPreferences.height + "p  ·  " + StreamingPreferences.fps
                        + " 帧/秒  ·  " + (qualitySettingsStore.automatic ? "自动码率"
                        : (StreamingPreferences.bitrateKbps / 1000).toFixed(1) + " Mbps")
                }
                Note {
                    font.pixelSize: uiTheme.captionSize
                    text: remoteSession.connected && remoteSession.metrics.latency >= 0
                        ? "延迟 " + remoteSession.metrics.latency + " ms"
                        : detail.shown || workbench.localUnavailable ? detail.stateLabel : "等待连接"
                }
            }
        }
    }

    Sheet {
        id: addSheet
        objectName: "workbenchAddDevice"
        onOpened: hostField.forceActiveFocus(Qt.PopupFocusReason)
        onClosed: if (!workbench.adding) hostField.clear()
        contentItem: ColumnLayout {
            spacing: uiTheme.space16
            Heading { text: "添加设备" }
            Note {
                Layout.fillWidth: true
                text: "输入同账号电脑的 Tailscale IPv4 地址，串流端口会自动同步。"
            }
            JRTextField {
                id: hostField
                objectName: "workbenchHostAddress"
                theme: uiTheme
                Layout.fillWidth: true
                placeholderText: "Tailscale IPv4 地址"
                Accessible.name: placeholderText
                inputMethodHints: Qt.ImhPreferNumbers | Qt.ImhNoPredictiveText
                enabled: !workbench.adding
                onAccepted: workbench.addDevice()
            }
            Note {
                Layout.fillWidth: true
                text: workbench.notice
                visible: text !== ""
            }
            RowLayout {
                Layout.alignment: Qt.AlignRight
                spacing: uiTheme.space8
                JRButton {
                    theme: uiTheme
                    text: "取消"
                    onClicked: addSheet.close()
                }
                JRButton {
                    theme: uiTheme
                    primary: true
                    loading: workbench.adding
                    text: "添加设备"
                    onClicked: workbench.addDevice()
                }
            }
        }
    }

    Sheet {
        id: updateSheet
        objectName: "workbenchUpdateSheet"
        property string digest: ""
        onOpened: postponeUpdate.forceActiveFocus(Qt.PopupFocusReason)
        onClosed: digest = ""
        onVisibleChanged: if (visible && !access.state.loggedIn) close()
        readonly property bool canApply: workbench.updateAvailable && digest === workbench.updateInfo.digest
        contentItem: ColumnLayout {
            spacing: uiTheme.space12
            Heading {
                Layout.fillWidth: true
                text: updateSheet.canApply ? "是否更新 giantsRemote？" : "软件更新"
            }
            Note {
                Layout.fillWidth: true
                text: "当前版本  " + (workbench.updateInfo.current || "未知")
                    + (workbench.updateAvailable ? "\n可用版本  " + workbench.updateInfo.version : "")
            }
            Note {
                Layout.fillWidth: true
                text: workbench.updateNotice || workbench.updateInfo.message || "正在检查可用版本…"
            }
            Note {
                Layout.fillWidth: true
                visible: updateSheet.canApply
                text: (workbench.updateInfo.local ? "将使用本机已验证的更新包。" : "将通过 Tailscale 下载并验证更新包。")
                    + (workbench.updateActiveSession ? "当前任务会保留，完成后可手动重启。" : "安装完成后自动重启 giantsRemote。")
            }
            RowLayout {
                Layout.alignment: Qt.AlignRight
                spacing: uiTheme.space8
                JRButton {
                    id: postponeUpdate
                    theme: uiTheme
                    text: updateSheet.canApply ? "暂不更新" : "关闭"
                    onClicked: updateSheet.close()
                }
                JRButton {
                    objectName: "workbenchCheckAgain"
                    theme: uiTheme
                    visible: !workbench.updateAvailable && !workbench.updateInfo.busy && !workbench.updateInfo.installed
                    enabled: !access.busy && !workbench.updateInfo.checking
                    text: workbench.updateInfo.checking ? "检查中…" : "重新检查"
                    onClicked: workbench.checkForUpdate()
                }
                JRButton {
                    objectName: "workbenchRestartUpdate"
                    theme: uiTheme
                    primary: true
                    visible: !!workbench.updateInfo.installed
                    enabled: !workbench.updateActiveSession
                    text: "立即重启"
                    onClicked: workbench.restartUpdatedApp()
                }
                JRButton {
                    objectName: "workbenchConfirmUpdate"
                    theme: uiTheme
                    primary: true
                    visible: workbench.updateAvailable
                    enabled: !access.busy
                    text: !updateSheet.canApply ? "查看新版" : workbench.updateActiveSession ? "更新，稍后重启" : "更新并重启"
                    onClicked: {
                        if (!updateSheet.canApply) {
                            updateSheet.digest = workbench.updateInfo.digest
                        } else {
                            workbench.updateNotice = ""
                            workbench.restartWhenInstalled = !workbench.updateActiveSession
                            if (!access.request({command:"install-update", digest:updateSheet.digest})) {
                                workbench.restartWhenInstalled = false
                                workbench.updateNotice = "未能开始更新，请重试。"
                            } else updateSheet.digest = ""
                        }
                    }
                }
            }
        }
    }
    Sheet {
        id: exitSheet
        objectName: "workbenchExitConfirm"
        onOpened: keepUsing.forceActiveFocus(Qt.PopupFocusReason)
        contentItem: ColumnLayout {
            spacing: uiTheme.space16
            Heading { text: "退出 giantsRemote？" }
            Note {
                Layout.fillWidth: true
                text: "系统托盘暂时不可用。选择最小化可继续在后台运行，退出后将停止接受远程连接。"
            }
            RowLayout {
                Layout.alignment: Qt.AlignRight
                spacing: uiTheme.space8
                JRButton {
                    objectName: "workbenchConfirmExit"
                    theme: uiTheme
                    danger: true
                    flat: true
                    text: "退出应用"
                    onClicked: workbench.quitApplication()
                }
                JRButton {
                    objectName: "workbenchMinimize"
                    theme: uiTheme
                    text: "最小化"
                    onClicked: {
                        exitSheet.close()
                        workbench.Window.window.showMinimized()
                    }
                }
                JRButton {
                    id: keepUsing
                    objectName: "workbenchKeepUsing"
                    theme: uiTheme
                    text: "继续使用"
                    primary: true
                    onClicked: exitSheet.close()
                }
            }
        }
    }

    Sheet {
        id: removeSheet
        objectName: "workbenchRemoveDeviceConfirm"
        property string deviceId: ""
        property string deviceName: ""
        onOpened: keepDevice.forceActiveFocus(Qt.PopupFocusReason)
        contentItem: ColumnLayout {
            spacing: uiTheme.space16
            Heading { text: "移除设备？" }
            Note {
                Layout.fillWidth: true
                text: "将从账号设备列表中移除“" + removeSheet.deviceName + "”，并清除本机保存的配对记录。要撤销对方连接本机的权限，请到「账号与设备」操作。"
            }
            RowLayout {
                Layout.alignment: Qt.AlignRight
                spacing: uiTheme.space8
                JRButton {
                    id: keepDevice
                    theme: uiTheme
                    text: "取消"
                    onClicked: removeSheet.close()
                }
                JRButton {
                    objectName: "workbenchConfirmRemoveDevice"
                    theme: uiTheme
                    text: "移除设备"
                    danger: true
                    enabled: !access.busy && !workbench.inProgress
                    onClicked: {
                        const device = workbench.selection
                        if (removeSheet.deviceId !== device.accountId) {
                            workbench.notice = "设备列表已更新，请重新选择设备。"
                        } else if (access.request({command:"account-remove", id:removeSheet.deviceId})) {
                            if (device.row !== undefined) computers.deleteComputer(device.row)
                            workbench.selectedId = ""
                            workbench.refreshSelection()
                        } else {
                            workbench.notice = "本机服务暂时无法移除设备，请重试。"
                        }
                        removeSheet.close()
                    }
                }
            }
        }
    }

    Sheet {
        id: localAccessSheet
        objectName: "workbenchLocalAccess"
        width: Math.min(540 * appearance.textScale, workbench.width - uiTheme.space32)
        height: Math.min(Math.ceil(412 * appearance.textScale), workbench.height - uiTheme.space32)
        contentItem: ScrollView {
            id: localAccessScroll
            ScrollBar.horizontal.policy: ScrollBar.AlwaysOff
            ScrollBar.vertical.policy: ScrollBar.AsNeeded
            // Reserve a constant gutter so background polling cannot resize the sheet.
            contentWidth: Math.max(0, availableWidth - uiTheme.space12)
            contentHeight: localAccessPane.implicitHeight
            clip: true
            LocalAccessPane {
                id: localAccessPane
                width: localAccessScroll.contentWidth
                theme: uiTheme
                active: localAccessSheet.visible
                access: workbench.accountAccess
                onDone: localAccessSheet.close()
            }
        }
    }

    // Do not flash a sign-in form before the helper has checked the remembered identity.
    ColumnLayout {
        anchors.centerIn: parent
        visible: !loginScreen.visible && !workspace.visible
        spacing: uiTheme.space12
        Image {
            Layout.alignment: Qt.AlignHCenter
            source: "qrc:/jrc/app-icon.png"
            sourceSize: Qt.size(uiTheme.space48 * 2,uiTheme.space48 * 2)
            Layout.preferredWidth: uiTheme.space48
            Layout.preferredHeight: uiTheme.space48
        }
        Note { text: "正在恢复账号…" }
    }
    Rectangle {
        id: loginScreen
        objectName: "workbenchLogin"
        anchors.fill: parent
        visible: !access.state.loggedIn && (access.state.loggedIn !== undefined || !!access.state.message)
        color: uiTheme.background
        z: 10
        readonly property bool tight: height < 560 * appearance.textScale
        ColumnLayout {
            anchors.centerIn: parent
            width: Math.min(360 * appearance.textScale, parent.width - uiTheme.space48)
            spacing: loginScreen.tight ? uiTheme.space12 : uiTheme.space16
            Image {
                source: "qrc:/jrc/app-icon.png"
                Layout.alignment: Qt.AlignHCenter
                Layout.preferredWidth: loginScreen.tight ? 54 : 68
                Layout.preferredHeight: Layout.preferredWidth
                sourceSize: Qt.size(136, 136)
                fillMode: Image.PreserveAspectFit
                Accessible.ignored: true
            }
            Heading {
                text: "登录 giantsRemote"
                Layout.alignment: Qt.AlignHCenter
                font.pixelSize: uiTheme.headingSize
            }
            Note {
                Layout.fillWidth: true
                horizontalAlignment: Text.AlignHCenter
                text: "首次使用时直接设置账号和密码。在其他电脑上使用相同的信息登录，即可同步设备。"
            }
            JRTextField {
                id: accountName
                objectName: "workbenchUsername"
                theme: uiTheme
                Layout.fillWidth: true
                Layout.preferredHeight: uiTheme.rowHeight
                placeholderText: "账号"
                Accessible.name: placeholderText
                maximumLength: 128
                enabled: !access.busy
                leftPadding: uiTheme.space40
                onAccepted: accountPassword.forceActiveFocus(Qt.TabFocusReason)
                JRIcon {
                    anchors.left: parent.left
                    anchors.leftMargin: uiTheme.space12
                    anchors.verticalCenter: parent.verticalCenter
                    theme: uiTheme
                    source: "qrc:/jrc/icons/circle-user-round.svg"
                    color: uiTheme.secondaryLabel
                }
            }
            JRTextField {
                id: accountPassword
                objectName: "workbenchPassword"
                theme: uiTheme
                Layout.fillWidth: true
                Layout.preferredHeight: uiTheme.rowHeight
                placeholderText: "密码"
                Accessible.name: placeholderText
                maximumLength: 1024
                echoMode: reveal.down ? TextInput.Normal : TextInput.Password
                inputMethodHints: Qt.ImhSensitiveData | Qt.ImhNoPredictiveText
                enabled: !access.busy
                leftPadding: uiTheme.space40
                rightPadding: reveal.width + uiTheme.space8
                onAccepted: loginButton.login()
                JRIcon {
                    anchors.left: parent.left
                    anchors.leftMargin: uiTheme.space12
                    anchors.verticalCenter: parent.verticalCenter
                    theme: uiTheme
                    source: "qrc:/jrc/icons/lock-keyhole.svg"
                    color: uiTheme.secondaryLabel
                }
                JRIconButton {
                    id: reveal
                    anchors.right: parent.right
                    anchors.rightMargin: uiTheme.space4
                    anchors.verticalCenter: parent.verticalCenter
                    theme: uiTheme
                    text: "按住显示密码"
                    icon.source: down ? "qrc:/jrc/icons/eye-off.svg" : "qrc:/jrc/icons/eye.svg"
                }
            }
            JRButton {
                id: loginButton
                objectName: "workbenchLoginSubmit"
                theme: uiTheme
                Layout.fillWidth: true
                Layout.preferredHeight: uiTheme.rowHeight
                primary: true
                loading: access.busy
                text: access.state.helperUnavailable ? "重试本机服务" : "登录并记住"
                enabled: !access.busy && (!!access.state.helperUnavailable ||
                                           (accountName.text.trim() !== "" && accountPassword.text !== ""))
                function login() {
                    if (access.state.helperUnavailable) { access.retryNow(); return }
                    if (enabled && access.request({ command: "login", username: accountName.text, password: accountPassword.text }))
                        accountPassword.clear()
                }
                onClicked: login()
            }
            Note {
                Layout.fillWidth: true
                horizontalAlignment: Text.AlignHCenter
                text: access.state.message || "登录信息会加密保存在本机。"
                maximumLineCount: 3
                elide: Text.ElideRight
            }
            Note {
                Layout.fillWidth: true
                horizontalAlignment: Text.AlignHCenter
                text: "Tailscale · " + (access.state.network || "正在检测")
                font.pixelSize: uiTheme.captionSize
            }
        }
    }

    Sheet {
        id: qualitySheet
        objectName: "workbenchQuality"
        title: "串流设置"
        onOpened: {
            resolution.currentIndex = StreamingPreferences.height === 720 ? 0 : StreamingPreferences.height === 1440 ? 2 : 1
            refreshRate.currentIndex = Math.max(0, [30,60,90,144].indexOf(StreamingPreferences.fps))
            autoRate.checked = qualitySettingsStore.automatic
            bitrate.value = Math.min(100, Math.max(1, StreamingPreferences.bitrateKbps / 1000))
            resolution.forceActiveFocus(Qt.PopupFocusReason)
        }
        contentItem: ColumnLayout {
            spacing: 0
            JRSettingsRow {
                theme: uiTheme
                title: "请求分辨率"
                WorkbenchSelect {
                    id: resolution
                    objectName: "workbenchResolution"
                    theme: uiTheme
                    model: ["720p", "1080p", "1440p（2K）"]
                    Accessible.name: "请求分辨率"
                }
            }
            Rule {}
            JRSettingsRow {
                theme: uiTheme
                title: "请求帧率"
                WorkbenchSelect {
                    id: refreshRate
                    objectName: "workbenchFrameRate"
                    theme: uiTheme
                    model: ["30 帧/秒", "60 帧/秒", "90 帧/秒", "144 帧/秒"]
                    Accessible.name: "请求帧率"
                }
            }
            Rule {}
            JRSettingsRow {
                theme: uiTheme
                title: autoRate.checked ? "起始码率（每屏）" : "目标码率"
                Note { text: (autoRate.checked ? autoRate.startMbps : bitrate.value).toFixed(1) + " Mbps" }
            }
            JRSlider {
                id: bitrate
                objectName: "workbenchBitrate"
                theme: uiTheme
                Layout.fillWidth: true
                Layout.topMargin: -uiTheme.space8
                from: 1
                to: 100
                stepSize: 0.5
                enabled: !autoRate.checked
                Accessible.name: "目标码率 Mbps"
            }
            JRSettingsRow {
                theme: uiTheme
                title: "根据网络自动调整码率"
                JRSwitch {
                    id: autoRate
                    objectName: "workbenchAutoRate"
                    theme: uiTheme
                    Accessible.name: "根据网络自动调整码率"
                    readonly property real startMbps: StreamingPreferences.getDefaultBitrate(
                        [1280,1920,2560][Math.max(0,resolution.currentIndex)],
                        [720,1080,1440][Math.max(0,resolution.currentIndex)],
                        [30,60,90,144][Math.max(0,refreshRate.currentIndex)], StreamingPreferences.enableYUV444) / 1000
                }
            }
            Rule {}
            RowLayout {
                Layout.fillWidth: true
                Layout.topMargin: uiTheme.space16
                spacing: uiTheme.space8
                JRButton {
                    theme: uiTheme
                    icon.source: "qrc:/jrc/icons/palette.svg"
                    text: "显示选项"
                    flat: true
                    onClicked: {
                        qualitySheet.close()
                        displaySheet.open()
                    }
                }
                Item { Layout.fillWidth: true }
                JRButton { theme: uiTheme; text: "取消"; onClicked: qualitySheet.close() }
                JRButton {
                    objectName: "workbenchApplyQuality"
                    theme: uiTheme
                    Layout.minimumWidth: uiTheme.fontSize(72)
                    primary: true
                    text: "应用"
                    onClicked: {
                        remoteSession.discardRateHistory()
                        StreamingPreferences.width = [1280, 1920, 2560][resolution.currentIndex]
                        StreamingPreferences.height = [720, 1080, 1440][resolution.currentIndex]
                        StreamingPreferences.fps = [30, 60, 90, 144][refreshRate.currentIndex]
                        qualitySettingsStore.automatic = autoRate.checked
                        StreamingPreferences.bitrateKbps = autoRate.checked ? StreamingPreferences.getDefaultBitrate(
                            StreamingPreferences.width, StreamingPreferences.height, StreamingPreferences.fps,
                            StreamingPreferences.enableYUV444) : Math.round(bitrate.value * 1000)
                        StreamingPreferences.save()
                        qualitySheet.close()
                    }
                }
            }
        }
    }

    Sheet {
        id: displaySheet
        title: "显示选项"
        contentItem: ColumnLayout {
            spacing: 0
            JRSettingsRow {
                theme: uiTheme
                title: "文字大小"
                JRSegmentedControl {
                    theme: uiTheme
                    Accessible.name: "文字大小"
                    model: ["标准", "放大"]
                    currentIndex: appearance.textScale > 1 ? 1 : 0
                    onActivated: index => appearance.textScale = index === 1 ? 1.25 : 1
                }
            }
            Rule {}
            JRSettingsRow {
                theme: uiTheme
                title: "跟随系统配色"
                JRSwitch {
                    theme: uiTheme
                    Accessible.name: "跟随系统配色"
                    checked: appearance.followSystem
                    onToggled: appearance.followSystem = checked
                }
            }
            Rule {}
            JRSettingsRow {
                theme: uiTheme
                title: "减少透明度"
                JRSwitch {
                    theme: uiTheme
                    Accessible.name: "减少透明度"
                    checked: appearance.solidSurfaces
                    onToggled: appearance.solidSurfaces = checked
                }
            }
            Rule {}
            JRSettingsRow {
                theme: uiTheme
                title: "减少动态效果"
                JRSwitch {
                    theme: uiTheme
                    Accessible.name: "减少动态效果"
                    checked: appearance.reducedMotion
                    onToggled: appearance.reducedMotion = checked
                }
            }
            Rule {}
            JRSettingsRow {
                theme: uiTheme
                title: "增强对比度"
                JRSwitch {
                    theme: uiTheme
                    Accessible.name: "增强对比度"
                    checked: appearance.highContrast
                    onToggled: appearance.highContrast = checked
                }
            }
            JRButton {
                Layout.alignment: Qt.AlignRight
                Layout.topMargin: uiTheme.space16
                Layout.minimumWidth: uiTheme.fontSize(72)
                theme: uiTheme
                text: "完成"
                primary: true
                onClicked: displaySheet.close()
            }
        }
    }
}
