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
    readonly property color ink: uiTheme.label
    readonly property color secondary: uiTheme.secondaryLabel
    readonly property color blue: uiTheme.focus
    readonly property color green: uiTheme.success
    readonly property bool hasDevice: selection.accountId !== undefined
    readonly property var accountDevices: access.state.accountDevices || []
    readonly property alias accountAccess: access
    property string selectedId: ""
    property var selection: ({})
    property string notice: ""
    property string pairingId: ""
    property string pairingCode: ""
    property bool adding: false
    property bool connecting: false
    property bool resumeIntent: false
    property bool reconnecting: false
    property bool cancelled: false
    property bool pollingDevices: false
    property int recoveryAttempts: 0
    property int recoveryGeneration: 0
    property double recoveryDeadline: 0
    property string recoveryDevice: ""
    property bool controlMode: true
    property double connectedAt: 0
    property string activeHostName: ""
    property string activeNativeId: ""

    Settings {
        id: appearance
        objectName: "workbenchAppearance"
        category: "Workbench"
        property bool followSystem: false
        property bool solidSurfaces: false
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
    Timer {
        interval: 2000; repeat: true; running: true
        onTriggered: access.request({command:"status"})
    }
    Connections {
        target: access
        function onChanged() {
            workbench.refreshSelection()
            if (workbench.adding && !access.busy) {
                workbench.adding=false
                workbench.notice=access.state.message || ""
                if(access.state.ok) { hostField.clear(); addSheet.close() }
            }
            if(!access.state.loggedIn && remoteSession.running) workbench.cancelPendingConnection()
            const ready=access.state.readyPair || {}
            if(workbench.pairingId !== "" && ready.address === workbench.selection.peerAddress &&
                    workbench.selection.row !== undefined && !workbench.pairingNativeStarted) {
                workbench.pairingNativeStarted=true
                computers.pairAccountComputer(workbench.selection.row,ready.pin,ready.serverCertificate)
                access.request({command:"pair-consumed"})
            } else if(workbench.pairingId !== "" && !access.busy && access.state.ok === false) {
                workbench.pairingId="";workbench.notice=access.state.message || "设备验证失败。"
            }
            workbench.discoverAccountDevices()
        }
    }
    property bool pairingNativeStarted: false
    property var discoveredAddresses: ({})
    Timer { interval: 5000; repeat: true; running: !!access.state.loggedIn; onTriggered: workbench.discoverAccountDevices() }
    PeerServices { id: peerServices }
    RemoteWorkspace {
        id: remoteWorkspace
        objectName: "workbenchRemoteWorkspace"
        onLastWindowClosed: workbench.cancelPendingConnection()
    }
    Connections {
        target: peerServices
        function onChanged() { if(remoteWorkspace.active)remoteWorkspace.setDisplays(peerServices.displays) }
    }
    RemoteSession {
        id: remoteSession
        objectName: "workbenchRemoteSession"
        onConnectionStarted: {
            remoteWorkspace.begin(controlMode)
            peerServices.start(ComputerManager,workbench.activeNativeId)
            workbench.connectedAt = Date.now()
            recoveryDelay.stop()
            workbench.notice = ""
        }
        onChanged: if (connected) workbench.controlMode = controlMode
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
        model: remoteWorkspace
        delegate: RemoteViewer {
            required property DisplayGroup displayGroup
            group: displayGroup
            workspace: remoteWorkspace
            session: remoteSession
            services: peerServices
            theme: uiTheme
            hostName: workbench.activeHostName || "远程电脑"
            connectedAt: workbench.connectedAt
        }
    }

    Component.onCompleted: {
        computers.initialize(ComputerManager)
        access.initialize()
        refreshSelection()
    }

    StackView.onActivated: {
        if (workbench.Window.window) workbench.Window.window.title = "JavaRemote · 工作台"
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
        if (!exitSheet.visible) exitSheet.open()
    }

    Keys.onEscapePressed: event => {
        if (!reconnecting && !connecting) {
            event.accepted = false
            return
        }
        cancelPendingConnection()
    }

    function refreshSelection() {
        const peer = accountDevices.find(device => device.id === selectedId) || accountDevices[0]
        if(!access.state.loggedIn || !peer) {selection={};selectedId="";return}
        const native = computers.workbenchDeviceAtAddress(peer.address)
        selection = Object.assign({},native,{accountId:peer.id,name:peer.name,peerAddress:peer.address,
            address:peer.address+":"+peer.port, online:!!peer.online,unknown:false,paired:!!native.paired&&native.certificate===peer.certificate})
        selectedId = peer.id
    }

    function discoverAccountDevices() {
        if(!access.state.loggedIn)return
        const now=Date.now()
        for(const peer of accountDevices) {
            if(!peer.online || now-(discoveredAddresses[peer.id] || 0)<15000)continue
            const native=computers.workbenchDeviceAtAddress(peer.address)
            if(native.row !== undefined && native.online)continue
            discoveredAddresses[peer.id]=now
            ComputerManager.addNewHostManually(peer.address+":"+peer.port)
        }
    }

    function chooseDevice(id) {
        if (connecting || pairingId !== "") return
        if (reconnecting && id !== selectedId) cancelRecovery()
        selectedId = id
        resumeIntent = false
        notice = ""
        refreshSelection()
    }

    function hostAddress(input) {
        const parts = input.trim().match(/^(127\.0\.0\.1|100\.(?:0|[1-9]\d{0,2})\.(?:0|[1-9]\d{0,2})\.(?:0|[1-9]\d{0,2}))(?::([1-9]\d{0,4}))?$/)
        if (!parts) return ""
        const octets = parts[1].split(".").map(Number)
        const port = parts[2] ? Number(parts[2]) : 47989
        if (port < 1029 || port > 65514 ||
                (octets[0] === 100 && (octets[1] < 64 || octets[1] > 127 || octets[2] > 255 || octets[3] > 255))) return ""
        return parts[1] + ":" + port
    }

    function addDevice() {
        const address = hostAddress(hostField.text)
        if (address === "" || address.startsWith("127.")) {
            notice = "请输入另一台电脑的 Tailscale IPv4 地址。"
            hostField.forceActiveFocus()
            return
        }
        if (adding) return
        adding = true
        notice = "正在检测设备…"
        if(!access.request({command:"account-add",address:address.split(":")[0]}))adding=false
    }

    function pairDevice() {
        if (!hasDevice || selection.row === undefined || !selection.online || selection.paired || pairingId !== "") {
            notice="设备正在准备连接，请稍后重试。";return
        }
        pairingId = selectedId
        pairingNativeStarted=false
        notice="正在验证账号并连接设备…"
        if(!access.request({command:"pair-peer",address:selection.peerAddress,pin:computers.generatePinString()})) {
            pairingId="";notice="本机状态正在更新，请稍后重试。"
        }
    }

    function launchDesktop(automatic) {
        if (!hasDevice || selection.row === undefined || connecting || (!automatic && (!selection.online || !selection.paired))) return false
        if (!automatic) {
            recoveryAttempts = 0
            recoveryDevice = selectedId
        }
        cancelled = false
        connecting = true
        notice = "正在读取桌面…"
        connectedAt = 0
        activeHostName=selection.name
        activeNativeId=selection.id
        if (!remoteSession.start(selection.id, controlMode)) {
            connecting = false
            notice = "无法打开远控窗口，请稍后重试。"
            if (reconnecting) recoveryDelay.restart()
            return false
        }
        return true
    }

    function desktopFinished(rendered, interrupted, displaySwitched, error) {
        connecting = false
        if (rendered) {
            resumeIntent = true
            if (displaySwitched || (connectedAt > 0 && Date.now() - connectedAt >= 20000)) {
                recoveryAttempts = 0
                reconnecting = false
            }
        }
        if (cancelled) {
            cancelRecovery()
        } else if (interrupted || (reconnecting && !rendered && error !== "")) {
            if (!reconnecting) {
                reconnecting = true
                ++recoveryGeneration
                recoveryDeadline = Date.now() + 45000
            }
            notice = "连接中断，正在等待主机恢复。"
        } else {
            reconnecting = false
            notice = error !== "" ? error : "会话已断开，可以重新连接。"
        }
        if (reconnecting) recoveryDelay.restart()
    }

    function cancelPendingConnection() {
        cancelled = true
        if (remoteSession.running) remoteSession.stop()
        else connecting = false
        cancelRecovery()
    }

    function cancelRecovery() {
        recoveryDelay.stop()
        ++recoveryGeneration
        reconnecting = false
        notice = "已停止连接。"
    }

    function canRecover() {
        if (!reconnecting || connecting) return false
        refreshSelection()
        if (!hasDevice || selection.accountId !== recoveryDevice ||
                Date.now() >= recoveryDeadline || recoveryAttempts >= 2) {
            cancelRecovery()
            notice = "未能恢复连接。请确认主机在线且配对仍有效。"
            return false
        }
        return true
    }

    Timer {
        id: recoveryDelay
        interval: 450
        onTriggered: {
            if (workbench.canRecover() &&
                    !computers.probeWorkbenchRecovery(workbench.selection.id, workbench.recoveryGeneration)) {
                restart()
            }
        }
    }

    Connections {
        target: computers
        function onWorkbenchRecoveryProbed(id, generation, result, runningApp) {
            if (!workbench.reconnecting || workbench.connecting) return
            if (id !== workbench.selection.id || generation !== workbench.recoveryGeneration) {
                recoveryDelay.restart()
                return
            }
            if (!workbench.canRecover()) return
            if (result === ComputerModel.PairingInvalid) {
                workbench.cancelRecovery()
                workbench.notice = "此设备需要重新配对。"
            } else if (result === ComputerModel.HostReady) {
                console.info("JavaRemote verified paired host readiness for recovery")
                ++workbench.recoveryAttempts
                workbench.launchDesktop(true)
            } else {
                recoveryDelay.restart()
            }
        }
        function onRowsInserted() { workbench.refreshSelection() }
        function onRowsRemoved() { workbench.refreshSelection() }
        function onModelReset() { workbench.refreshSelection() }
        function onDataChanged() { workbench.refreshSelection() }
        function onPairingCompleted(error) {
            if (workbench.pairingId === "") return
            workbench.pairingId = ""
            workbench.pairingCode = ""
            workbench.refreshSelection()
            workbench.notice = error ? "连接验证未完成，请重试。" : "设备验证完成。"
            if(!error)workbench.launchDesktop(false)
        }
    }

    Connections {
        target: ComputerManager
        function onComputerAddCompleted(success) {
            workbench.refreshSelection()
        }
    }

    component Action: GlassButton {
        theme: uiTheme
    }

    component Title: Text {
        color: workbench.ink
        font.weight: Font.DemiBold
        textFormat: Text.PlainText
    }

    component Note: Text {
        color: workbench.secondary
        font.pixelSize: uiTheme.fontSize(13)
        textFormat: Text.PlainText
        wrapMode: Text.Wrap
    }

    component Rule: Rectangle {
        Layout.fillWidth: true
        implicitHeight: 1
        color: uiTheme.separator
    }

    component SheetTitle: Title {
        font.family: "Georgia"
        font.weight: Font.Normal
        font.pixelSize: uiTheme.fontSize(22)
        Accessible.role: Accessible.Heading
    }

    RowLayout {
        id: workspace
        enabled: !!access.state.loggedIn
        anchors.fill: parent
        spacing: 0

        Rectangle {
            Layout.preferredWidth: 240
            Layout.fillHeight: true
            color: uiTheme.background

            Rectangle {
                anchors.right: parent.right
                height: parent.height
                width: 1
                color: uiTheme.separator
            }

            ColumnLayout {
                anchors.fill: parent
                anchors.margins: uiTheme.margin
                spacing: uiTheme.gap

                RowLayout {
                    Layout.bottomMargin: 12
                    spacing: 10
                    Image {
                        source: "qrc:/jrc/app-icon.png"
                        Layout.preferredWidth: 32
                        Layout.preferredHeight: 32
                        sourceSize: Qt.size(64,64)
                        fillMode: Image.PreserveAspectFit
                    }
                    SheetTitle { text: "JavaRemote" }
                }
                Action {
                    objectName: "workbenchOpenHost"
                    text: access.state.online ? "本机在线 · 账号与设备" : "账号与设备"
                    Layout.fillWidth: true
                    onClicked: localAccessSheet.open()
                }

                RowLayout {
                    Layout.fillWidth: true
                    Title { text: "设备"; font.pixelSize: uiTheme.fontSize(13); Layout.fillWidth: true }
                    Action {
                        text: "+"
                        flat: true
                        Accessible.name: "添加设备"
                        implicitWidth: uiTheme.controlHeight
                        onClicked: addSheet.open()
                    }
                }

                ListView {
                    id: deviceList
                    Layout.fillWidth: true
                    Layout.fillHeight: true
                    model: workbench.accountDevices
                    spacing: 4
                    clip: true
                    boundsBehavior: Flickable.StopAtBounds
                    ScrollBar.vertical: ScrollBar {}
                    delegate: ItemDelegate {
                        id: device
                        required property var modelData
                        readonly property string deviceId: modelData.id
                        readonly property string name: modelData.name
                        readonly property bool online: modelData.online
                        readonly property bool paired: online
                        readonly property bool statusUnknown: false
                        width: ListView.view.width
                        implicitHeight: uiTheme.rowHeight
                        padding: uiTheme.rowInset
                        topPadding: 0
                        bottomPadding: 0
                        hoverEnabled: true
                        highlighted: deviceId === workbench.selectedId
                        Accessible.name: name
                        Accessible.description: statusUnknown ? "检测中" : !online ? "离线" : paired ? "可连接" : "待配对"
                        onClicked: workbench.chooseDevice(deviceId)
                        background: Rectangle {
                            radius: uiTheme.fieldRadius
                            color: device.highlighted ? uiTheme.selection : device.hovered ? uiTheme.surface : "transparent"
                            border.width: device.visualFocus || (uiTheme.highContrast && device.highlighted) ? 1 : 0
                            border.color: device.visualFocus ? workbench.blue : uiTheme.separator
                            Behavior on color { ColorAnimation { duration: uiTheme.microMotion } }
                        }
                        contentItem: RowLayout {
                            spacing: 8
                            Rectangle {
                                Layout.preferredWidth: 7
                                Layout.preferredHeight: 7
                                radius: 4
                                color: device.online ? workbench.green : workbench.secondary
                                opacity: device.statusUnknown ? 0.52 : 1
                            }
                            ColumnLayout {
                                Layout.fillWidth: true
                                spacing: 2
                                Title {
                                    Layout.fillWidth: true
                                    text: device.name
                                    elide: Text.ElideRight
                                    font.pixelSize: uiTheme.fontSize(13)
                                }
                                Note {
                                    text: device.statusUnknown ? "检测中" : !device.online ? "离线" : device.paired ? "可连接" : "待配对"
                                    font.pixelSize: uiTheme.fontSize(11)
                                }
                            }
                        }
                    }
                }

            }
        }

        Rectangle {
            Layout.fillWidth: true
            Layout.fillHeight: true
            color: uiTheme.surface

            Rectangle {
                width: parent.width
                height: uiTheme.controlHeight + 20
                color: uiTheme.raisedSurface
                Rule { anchors.bottom: parent.bottom; width: parent.width; height: 1 }
            }

            ColumnLayout {
                anchors.fill: parent
                anchors.margins: uiTheme.margin
                anchors.topMargin: 10
                anchors.bottomMargin: 10
                spacing: uiTheme.gap

                RowLayout {
                    Layout.fillWidth: true
                    Title { Layout.fillWidth: true; text: "连接"; font.pixelSize: uiTheme.fontSize(15) }
                    Action {
                        objectName: "workbenchOpenQuality"
                        text: "串流设置"
                        onClicked: qualitySheet.open()
                    }
                }

                Item { Layout.fillHeight: true }

                Item {
                    Layout.alignment: Qt.AlignHCenter
                    Layout.preferredWidth: 42
                    Layout.preferredHeight: 34
                    Layout.bottomMargin: 4
                    Rectangle {
                        width: 42
                        height: 26
                        radius: 5
                        color: "transparent"
                        border.color: workbench.secondary
                        border.width: 1
                    }
                    Rectangle { x: 20; y: 26; width: 2; height: 6; color: workbench.secondary }
                    Rectangle { x: 12; y: 32; width: 18; height: 1; color: workbench.secondary }
                }

                Title {
                    Layout.fillWidth: true
                    text: workbench.hasDevice ? workbench.selection.name : "连接另一台电脑"
                    font.pixelSize: uiTheme.fontSize(22)
                    horizontalAlignment: Text.AlignHCenter
                    elide: Text.ElideRight
                }
                Note {
                    Layout.alignment: Qt.AlignHCenter
                    Layout.maximumWidth: 420
                    horizontalAlignment: Text.AlignHCenter
                    text: !workbench.hasDevice ? "在另一台电脑使用相同账号和密码登录，设备会自动同步。也可以填写对方 Tailscale IP。"
                          : workbench.selection.unknown ? "正在检测设备是否可达。"
                          : !workbench.selection.online ? "设备离线。主机恢复后可重新连接。"
                          : !workbench.selection.paired ? "账号已验证，点击开始控制即可连接。"
                          : workbench.selection.address
                    color: workbench.hasDevice && workbench.selection.online ? workbench.green : workbench.secondary
                }

                Note {
                    Layout.alignment: Qt.AlignHCenter
                    Layout.maximumWidth: 450
                    horizontalAlignment: Text.AlignHCenter
                    visible: text !== ""
                    text: workbench.notice
                }

                ColumnLayout {
                    visible: remoteSession.connected
                    Layout.alignment: Qt.AlignHCenter
                    spacing: uiTheme.gap
                    Note {
                        Layout.alignment: Qt.AlignHCenter
                        text: (remoteSession.controlMode ? "控制模式" : "观看模式")
                              + (remoteSession.minimized ? " · 远控窗口已最小化" : " · 远控窗口已打开")
                    }
                    RowLayout {
                        Layout.alignment: Qt.AlignHCenter
                        Action {
                            objectName: "workbenchControlMode"
                            text: "控制模式"
                            primary: remoteSession.controlMode
                            onClicked: remoteSession.setControl(true)
                        }
                        Action {
                            objectName: "workbenchWatchMode"
                            text: "观看模式"
                            primary: !remoteSession.controlMode
                            onClicked: remoteSession.setControl(false)
                        }
                    }
                    Flow {
                        Layout.preferredWidth: Math.min(460, workbench.width - 2 * uiTheme.margin - 240)
                        Layout.alignment: Qt.AlignHCenter
                        spacing: 8
                        Action {
                            objectName: "workbenchShowRemote"
                            text: remoteSession.minimized ? "恢复远控窗口" : "显示远控窗口"
                            onClicked: remoteSession.showWindow()
                        }
                        Action {
                            objectName: "workbenchMinimizeRemote"
                            text: "最小化远控窗口"
                            enabled: !remoteSession.minimized
                            onClicked: remoteSession.minimizeWindow()
                        }
                        Action {
                            objectName: "workbenchCloseRemote"
                            text: "关闭远控窗口"
                            onClicked: workbench.cancelPendingConnection()
                        }
                    }
                }

                Item { Layout.fillHeight: true }

                Rule { Layout.leftMargin: -uiTheme.margin; Layout.rightMargin: -uiTheme.margin }
                RowLayout {
                    Layout.fillWidth: true
                    Layout.topMargin: 2
                    spacing: uiTheme.rowInset
                    Note {
                        Layout.fillWidth: true
                        text: "请求 " + StreamingPreferences.height + "p  ·  " + StreamingPreferences.fps
                              + " 帧/秒  ·  " + (StreamingPreferences.bitrateKbps / 1000).toFixed(1) + "\u00a0Mbps"
                        wrapMode: Text.WordWrap
                    }
                    Action {
                        objectName: "workbenchRemoveDevice"
                        text: "移除设备"
                        visible: workbench.hasDevice
                        enabled: !workbench.connecting && !workbench.reconnecting && workbench.pairingId === ""
                        onClicked: {
                            removeSheet.deviceId = workbench.selectedId
                            removeSheet.deviceName = workbench.selection.name || "此设备"
                            removeSheet.open()
                        }
                    }
                    Action {
                        objectName: "workbenchStartWatching"
                        text: "观看模式"
                        visible: workbench.hasDevice && workbench.selection.online && workbench.selection.paired
                                 && !workbench.connecting && !workbench.reconnecting
                        onClicked: {
                            workbench.controlMode = false
                            workbench.launchDesktop(false)
                        }
                    }
                    Action {
                        objectName: "workbenchStartControl"
                        primary: !workbench.reconnecting && !workbench.connecting
                        enabled: workbench.connecting ||
                                 (workbench.pairingId === "" &&
                                  (workbench.reconnecting || !workbench.hasDevice || workbench.selection.online))
                        text: remoteSession.connected ? "关闭远控窗口" : workbench.connecting ? "取消连接" : workbench.reconnecting ? "取消恢复"
                              : !workbench.hasDevice ? "添加设备" : !workbench.selection.online ? "设备离线"
                              : !workbench.selection.paired ? "开始控制"
                              : workbench.resumeIntent ? "重新控制" : "开始控制"
                        onClicked: {
                            if (workbench.connecting || workbench.reconnecting) workbench.cancelPendingConnection()
                            else if (!workbench.hasDevice) addSheet.open()
                            else if (!workbench.selection.paired) { workbench.controlMode=true;workbench.pairDevice() }
                            else {
                                workbench.controlMode = true
                                workbench.launchDesktop(false)
                            }
                        }
                    }
                }
            }
        }
    }

    component Sheet: Popup {
        id: sheet
        parent: Overlay.overlay
        anchors.centerIn: parent
        width: parent ? Math.min(Math.round(420 * appearance.textScale), parent.width - 2 * uiTheme.margin) : 0
        padding: uiTheme.panelInset
        modal: true
        focus: true
        closePolicy: Popup.CloseOnEscape | Popup.CloseOnPressOutside
        Overlay.modal: Rectangle { color: "#55000000" }
        background: GlassPane {
            backdrop: workspace
            sampleOrigin: sheet.parent ? workspace.mapFromItem(sheet.parent, sheet.x, sheet.y) : Qt.point(0, 0)
            tint: uiTheme.raisedSurface
            solid: uiTheme.solidMaterials
            radius: uiTheme.panelRadius
            edgeColor: uiTheme.separator
        }
    }

    Sheet {
        id: addSheet
        objectName: "workbenchAddDevice"
        onOpened: hostField.forceActiveFocus()
        contentItem: ColumnLayout {
            spacing: 12
            SheetTitle { text: "添加设备" }
            TextField {
                id: hostField
                objectName: "workbenchHostAddress"
                Layout.fillWidth: true
                placeholderText: "输入对方的 Tailscale IP"
                Accessible.name: "对端 Tailscale IP 地址"
                palette.text: workbench.ink
                palette.placeholderText: workbench.secondary
                palette.highlight: uiTheme.selection
                palette.highlightedText: uiTheme.label
                font.pixelSize: uiTheme.fontSize(13)
                implicitHeight: uiTheme.controlHeight
                selectByMouse: true
                enabled: !workbench.adding
                onAccepted: workbench.addDevice()
                background: Rectangle {
                    radius: uiTheme.fieldRadius
                    color: uiTheme.surface
                    border.width: 1
                    border.color: hostField.activeFocus ? uiTheme.focus : uiTheme.separator
                }
            }
            Note { Layout.fillWidth: true; text: workbench.notice; visible: text !== "" }
            Action {
                Layout.alignment: Qt.AlignRight
                primary: true
                enabled: !workbench.adding
                text: workbench.adding ? "正在检测" : "添加设备"
                onClicked: workbench.addDevice()
            }
        }
    }

    Sheet {
        id: exitSheet
        objectName: "workbenchExitConfirm"
        onOpened: keepUsing.forceActiveFocus()
        contentItem: ColumnLayout {
            spacing: 12
            SheetTitle { text: "退出 JavaRemote？" }
            Note {
                Layout.fillWidth: true
                text: "退出会关闭工作台并停止本机远程访问。需要继续运行时，可以最小化窗口。"
            }
            RowLayout {
                Layout.alignment: Qt.AlignRight
                spacing: 8
                Action {
                    id: keepUsing
                    objectName: "workbenchKeepUsing"
                    text: "继续使用"
                    primary: true
                    Keys.onReturnPressed: exitSheet.close()
                    Keys.onEnterPressed: exitSheet.close()
                    onClicked: exitSheet.close()
                }
                Action {
                    objectName: "workbenchMinimize"
                    text: "最小化"
                    onClicked: {
                        exitSheet.close()
                        workbench.Window.window.showMinimized()
                    }
                }
                Action {
                    objectName: "workbenchConfirmExit"
                    text: "退出应用"
                    onClicked: {
                        workbench.Window.window.workbenchExitApproved = true
                        workbench.Window.window.close()
                        Qt.quit()
                    }
                }
            }
        }
    }

    Sheet {
        id: removeSheet
        objectName: "workbenchRemoveDeviceConfirm"
        property string deviceId: ""
        property string deviceName: ""
        contentItem: ColumnLayout {
            spacing: 12
            SheetTitle { text: "移除设备" }
            Note { Layout.fillWidth: true; text: "从账号设备列表中移除“" + removeSheet.deviceName + "”？" }
            RowLayout {
                Layout.alignment: Qt.AlignRight
                Action { text: "取消"; onClicked: removeSheet.close() }
                Action {
                    objectName: "workbenchConfirmRemoveDevice"
                    text: "移除"
                    primary: true
                    onClicked: {
                        const device = workbench.selection
                        if (access.request({command:"account-remove",id:removeSheet.deviceId})) {
                            if(device.row !== undefined)computers.deleteComputer(device.row)
                            workbench.selectedId = ""
                            workbench.refreshSelection()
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
        width: Math.min(620, workbench.width - 32)
        height: Math.min(Math.ceil(430 * appearance.textScale), workbench.height - 32)
        contentItem: ScrollView {
            id: localAccessScroll
            ScrollBar.horizontal.policy: ScrollBar.AlwaysOff
            ScrollBar.vertical.policy: ScrollBar.AsNeeded
            // Reserve the scrollbar gutter, so wrapped text cannot toggle its own scrollbar.
            contentWidth: Math.max(0, availableWidth - 14)
            contentHeight: localAccessPane.implicitHeight
            clip: true
            LocalAccessPane {
                id: localAccessPane
                width: localAccessScroll.contentWidth
                theme: uiTheme
                active: localAccessSheet.visible
                access: workbench.accountAccess
            }
        }
    }

    Rectangle {
        id: loginScreen
        objectName: "workbenchLogin"
        anchors.fill: parent
        visible: !access.state.loggedIn
        color: uiTheme.background
        z: 10
        MouseArea { anchors.fill: parent }
        ColumnLayout {
            anchors.centerIn: parent
            width: Math.min(360,parent.width-64)
            spacing: 16
            Image { source:"qrc:/jrc/app-icon.png"; Layout.alignment:Qt.AlignHCenter; Layout.preferredWidth:64; Layout.preferredHeight:64 }
            Title { text:"登录 JavaRemote"; Layout.alignment:Qt.AlignHCenter; font.pixelSize:uiTheme.fontSize(24) }
            Note { Layout.fillWidth:true; horizontalAlignment:Text.AlignHCenter; text:"首次使用直接设置账号和密码。其他电脑填写相同信息，即可共享设备列表。" }
            TextField {
                id: accountName
                objectName: "workbenchUsername"
                Layout.fillWidth:true
                placeholderText:"自定义账号"
                maximumLength:128
                enabled:!access.busy
                color:workbench.ink; placeholderTextColor:workbench.secondary
                selectByMouse:true
                implicitHeight:44
                background: Rectangle { color:uiTheme.surface; radius:10; border.color:accountName.activeFocus?uiTheme.focus:uiTheme.separator }
                onAccepted: accountPassword.forceActiveFocus()
            }
            TextField {
                id: accountPassword
                objectName: "workbenchPassword"
                Layout.fillWidth:true
                placeholderText:"密码"
                maximumLength:1024
                echoMode:TextInput.Password
                enabled:!access.busy
                color:workbench.ink; placeholderTextColor:workbench.secondary
                selectByMouse:true
                implicitHeight:44
                background: Rectangle { color:uiTheme.surface; radius:10; border.color:accountPassword.activeFocus?uiTheme.focus:uiTheme.separator }
                onAccepted: loginButton.login()
            }
            Action {
                id: loginButton
                objectName: "workbenchLoginSubmit"
                Layout.fillWidth:true
                primary:true
                text:access.busy?"正在处理…":"登录并记住"
                enabled:!access.busy&&accountName.text.trim()!==""&&accountPassword.text!==""
                function login() {
                    if(enabled&&access.request({command:"login",username:accountName.text,password:accountPassword.text}))accountPassword.clear()
                }
                onClicked:login()
            }
            Note { Layout.fillWidth:true; horizontalAlignment:Text.AlignHCenter; text:access.state.message || "登录信息会加密保存在本机。" }
            Note { Layout.fillWidth:true; horizontalAlignment:Text.AlignHCenter; text:"Tailscale · "+(access.state.network || "正在检测") }
        }
    }

    Sheet {
        id: qualitySheet
        objectName: "workbenchQuality"
        onOpened: {
            resolution.currentIndex = StreamingPreferences.height === 720 ? 0 : StreamingPreferences.height === 1440 ? 2 : 1
            refreshRate.currentIndex = StreamingPreferences.fps === 30 ? 0 : 1
            bitrate.value = Math.min(60, Math.max(1, StreamingPreferences.bitrateKbps / 1000))
            resolution.forceActiveFocus(Qt.PopupFocusReason)
        }
        contentItem: ColumnLayout {
            spacing: 0
            SheetTitle { text: "串流设置"; Layout.bottomMargin: 12 }
            Rule {}
            RowLayout {
                Layout.fillWidth: true
                Layout.preferredHeight: uiTheme.rowHeight
                Title { text: "请求分辨率"; font.pixelSize: uiTheme.fontSize(13); Layout.fillWidth: true }
                WorkbenchSelect {
                    id: resolution
                    objectName: "workbenchResolution"
                    theme: uiTheme
                    model: ["720p", "1080p", "1440p（2K）"]
                    Accessible.name: "请求分辨率"
                }
            }
            Rule {}
            RowLayout {
                Layout.fillWidth: true
                Layout.preferredHeight: uiTheme.rowHeight
                Title { text: "请求帧率"; font.pixelSize: uiTheme.fontSize(13); Layout.fillWidth: true }
                WorkbenchSelect {
                    id: refreshRate
                    objectName: "workbenchFrameRate"
                    theme: uiTheme
                    model: ["30 帧/秒", "60 帧/秒"]
                    Accessible.name: "请求帧率"
                }
            }
            Rule {}
            RowLayout {
                Layout.fillWidth: true
                Layout.topMargin: 12
                Title { text: "目标码率"; font.pixelSize: uiTheme.fontSize(13); Layout.fillWidth: true }
                Note {
                    text: bitrate.value.toFixed(1) + " Mbps"
                    font.family: Qt.platform.os === "windows" ? "Consolas" : "monospace"
                }
            }
            Slider {
                id: bitrate
                objectName: "workbenchBitrate"
                Layout.fillWidth: true
                Layout.topMargin: 2
                implicitHeight: uiTheme.controlHeight
                padding: 0
                from: 1; to: 60; stepSize: 0.5
                hoverEnabled: true
                Accessible.name: "目标码率 Mbps"
                background: Rectangle {
                    x: bitrate.handle.width / 2
                    y: (bitrate.height - height) / 2
                    width: bitrate.availableWidth - bitrate.handle.width
                    height: 4
                    radius: 2
                    color: uiTheme.track
                    Rectangle {
                        x: bitrate.mirrored ? parent.width - width : 0
                        width: parent.width * bitrate.position
                        height: parent.height
                        radius: parent.radius
                        color: uiTheme.accent
                    }
                }
                handle: Rectangle {
                    x: bitrate.visualPosition * (bitrate.availableWidth - width)
                    y: (bitrate.height - height) / 2
                    implicitWidth: uiTheme.fontSize(16)
                    implicitHeight: implicitWidth
                    radius: width / 2
                    color: bitrate.pressed ? uiTheme.focus : "white"
                    border.width: 1
                    border.color: bitrate.visualFocus || bitrate.hovered ? uiTheme.focus : "#40000000"
                    Behavior on color { ColorAnimation { duration: uiTheme.microMotion } }
                }
            }
            Rule { Layout.topMargin: 6 }
            RowLayout {
                Layout.fillWidth: true
                Layout.topMargin: 12
                Action {
                    text: "显示选项"
                    flat: true
                    onClicked: {
                        qualitySheet.close()
                        displaySheet.open()
                    }
                }
                Item { Layout.fillWidth: true }
                Action {
                    objectName: "workbenchApplyQuality"
                    implicitWidth: uiTheme.fontSize(72)
                    primary: true
                    text: "应用"
                    onClicked: {
                        StreamingPreferences.width = [1280, 1920, 2560][resolution.currentIndex]
                        StreamingPreferences.height = [720, 1080, 1440][resolution.currentIndex]
                        StreamingPreferences.fps = [30, 60][refreshRate.currentIndex]
                        StreamingPreferences.bitrateKbps = Math.round(bitrate.value * 1000)
                        StreamingPreferences.save()
                        qualitySheet.close()
                    }
                }
            }
        }
    }

    component AppearanceToggle: CheckBox {
        id: toggle
        Layout.fillWidth: true
        implicitHeight: uiTheme.controlHeight
        padding: 0
        spacing: 8
        hoverEnabled: true
        palette.windowText: workbench.ink
        font.pixelSize: uiTheme.fontSize(13)
        indicator: Rectangle {
            implicitWidth: 16
            implicitHeight: implicitWidth
            x: toggle.mirrored ? toggle.width - width : 0
            y: (toggle.height - height) / 2
            radius: 4
            color: toggle.checked ? uiTheme.primaryFill : toggle.hovered ? uiTheme.hoverSurface : uiTheme.surface
            border.width: 1
            border.color: toggle.visualFocus ? uiTheme.focus : uiTheme.separator
            Text {
                anchors.centerIn: parent
                font.pixelSize: 13
                text: "✓"
                color: "white"
                visible: toggle.checked
            }
        }
    }

    Sheet {
        id: displaySheet
        contentItem: ColumnLayout {
            spacing: uiTheme.gap
            SheetTitle { text: "显示选项" }
            Rule {}
            RowLayout {
                Layout.fillWidth: true
                Note { Layout.fillWidth: true; text: "文字大小" }
                Action {
                    text: appearance.textScale > 1 ? "恢复标准" : "放大文字"
                    Accessible.name: text
                    onClicked: appearance.textScale = appearance.textScale > 1 ? 1 : 1.25
                }
            }
            AppearanceToggle {
                text: "跟随系统配色"
                checked: appearance.followSystem
                onToggled: appearance.followSystem = checked
            }
            AppearanceToggle {
                text: "减少透明度"
                checked: appearance.solidSurfaces
                onToggled: appearance.solidSurfaces = checked
            }
            AppearanceToggle {
                text: "减少动态效果"
                checked: appearance.reducedMotion
                onToggled: appearance.reducedMotion = checked
            }
            AppearanceToggle {
                text: "增强对比度"
                checked: appearance.highContrast
                onToggled: appearance.highContrast = checked
            }
            Action { Layout.alignment: Qt.AlignRight; text: "完成"; primary: true; onClicked: displaySheet.close() }
        }
    }
}
