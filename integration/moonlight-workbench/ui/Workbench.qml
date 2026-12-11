import QtQuick
import QtQuick.Controls.Basic
import QtQuick.Layouts
import QtQuick.Window
import QtCore
import ComputerModel 1.0
import ComputerManager 1.0
import AppModel 1.0
import StreamingPreferences 1.0

Rectangle {
    id: workbench
    objectName: "JavaRemoteWorkbench"
    color: uiTheme.background

    readonly property bool dark: uiTheme.dark
    readonly property color ink: uiTheme.label
    readonly property color secondary: uiTheme.secondaryLabel
    readonly property color blue: uiTheme.focus
    readonly property color green: uiTheme.success
    readonly property bool hasDevice: selection.row !== undefined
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
    property int probedRunningApp: -1
    property double recoveryDeadline: 0
    property string recoveryDevice: ""
    property var appModel: null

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
    Component { id: appProvider; AppModel {} }

    Component.onCompleted: {
        computers.initialize(ComputerManager)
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

    Keys.onEscapePressed: event => {
        if (!reconnecting && appModel === null) {
            event.accepted = false
            return
        }
        cancelPendingConnection()
    }

    function refreshSelection() {
        selection = computers.workbenchDevice(selectedId)
        selectedId = selection.id || ""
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
        if (address === "") {
            notice = "请输入可用的 Tailscale IPv4，或本机回环地址。"
            hostField.forceActiveFocus()
            return
        }
        if (adding) return
        adding = true
        notice = "正在检测设备…"
        ComputerManager.addNewHostManually(address)
    }

    function pairDevice() {
        if (!hasDevice || !selection.online || selection.paired || pairingId !== "") return
        pairingId = selectedId
        pairingCode = computers.generatePinString()
        computers.pairComputer(selection.row, pairingCode)
        pairingSheet.open()
    }

    function launchDesktop(automatic) {
        if (!hasDevice || connecting || (!automatic && (!selection.online || !selection.paired))) return false
        if (!automatic) {
            probedRunningApp = -1
            recoveryAttempts = 0
            recoveryDevice = selectedId
        }
        cancelled = false
        connecting = true
        notice = "正在读取桌面…"
        appModel = appProvider.createObject(workbench)
        appModel.initialize(ComputerManager, selection.row, false)
        if (!tryDesktop()) appDeadline.restart()
        return true
    }

    function tryDesktop() {
        if (!connecting || appModel === null) return false
        const row = appModel.workbenchDesktopIndex()
        if (row < 0) return false
        const session = appModel.createSessionForApp(row)
        if (!session) return false
        session.workbenchMode = true
        session.workbenchRunningApp = probedRunningApp
        appDeadline.stop()
        appModel.destroy()
        appModel = null
        notice = resumeIntent ? "正在恢复连接…" : "正在建立连接…"
        let connectionError = ""
        let connectedAt = 0
        session.displayLaunchError.connect(function(message) { connectionError = message })
        session.connectionStarted.connect(function() {
            connectedAt = Date.now()
            recoveryDelay.stop()
            notice = ""
        })
        session.sessionFinished.connect(function() {
            connecting = false
            const rendered = session.workbenchHasRenderedVideo()
            const interrupted = session.workbenchNetworkInterrupted()
            if (rendered) {
                resumeIntent = true
                if (session.workbenchHostDisplaySwitched() || (connectedAt > 0 && Date.now() - connectedAt >= 20000)) {
                    recoveryAttempts = 0
                    reconnecting = false
                }
            }
            if (cancelled) {
                cancelRecovery()
            } else if (interrupted || (reconnecting && !rendered && connectionError !== "")) {
                if (!reconnecting) {
                    reconnecting = true
                    ++recoveryGeneration
                    recoveryDeadline = Date.now() + 45000
                }
                notice = "连接中断，正在等待主机恢复。"
            } else {
                reconnecting = false
                notice = connectionError !== "" ? connectionError : "会话已断开，可以重新连接。"
            }
        })
        session.readyForDeletion.connect(function() {
            if (reconnecting && !connecting) recoveryDelay.restart()
        })
        workbench.StackView.view.push("qrc:/gui/StreamSegue.qml",
                                     { session: session, appName: "桌面", isResume: resumeIntent,
                                       workbenchPreparationFailed: preparationFailed,
                                       workbenchCancelled: function() { cancelled = true } },
                                     StackView.Immediate)
        return true
    }

    function preparationFailed(error) {
        connecting = false
        if (cancelled) cancelRecovery()
        else if (reconnecting) recoveryDelay.restart()
        else notice = error || "串流未准备好，请检查主机后重试。"
    }

    function cancelPendingConnection() {
        appDeadline.stop()
        if (appModel !== null) appModel.destroy()
        appModel = null
        connecting = false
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
        if (!hasDevice || selection.id !== recoveryDevice ||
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
                    !computers.probeWorkbenchRecovery(workbench.recoveryDevice, workbench.recoveryGeneration)) {
                restart()
            }
        }
    }

    Timer {
        id: appDeadline
        interval: 6000
        onTriggered: {
            connecting = false
            if (appModel !== null) appModel.destroy()
            appModel = null
            if (reconnecting) recoveryDelay.restart()
            else notice = "未检测到可用桌面。请确认主机已启动串流。"
        }
    }

    Connections {
        target: appModel
        function onRowsInserted() { Qt.callLater(workbench.tryDesktop) }
        function onModelReset() { Qt.callLater(workbench.tryDesktop) }
    }

    Connections {
        target: computers
        function onWorkbenchRecoveryProbed(id, generation, result, runningApp) {
            if (!workbench.reconnecting || workbench.connecting) return
            if (id !== workbench.recoveryDevice || generation !== workbench.recoveryGeneration) {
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
                workbench.probedRunningApp = runningApp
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
            pairingSheet.close()
            workbench.refreshSelection()
            workbench.notice = error ? String(error) : "已配对，可以开始观看。"
        }
    }

    Connections {
        target: ComputerManager
        function onComputerAddCompleted(success) {
            if (!workbench.adding) return
            workbench.adding = false
            workbench.notice = success ? "" : "无法连接此地址。请确认主机已启动并且地址可达。"
            if (success) {
                hostField.clear()
                addSheet.close()
                workbench.refreshSelection()
            }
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

                SheetTitle { text: "JavaRemote"; Layout.bottomMargin: 12 }
                Action {
                    objectName: "workbenchOpenHost"
                    text: "允许本机被连接"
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
                    model: computers
                    spacing: 4
                    clip: true
                    boundsBehavior: Flickable.StopAtBounds
                    ScrollBar.vertical: ScrollBar {}
                    delegate: ItemDelegate {
                        id: device
                        required property string deviceId
                        required property string name
                        required property bool online
                        required property bool paired
                        required property bool statusUnknown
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
                    text: !workbench.hasDevice ? "填写另一台电脑的 Tailscale IP，并在对方确认配对。"
                          : workbench.selection.unknown ? "正在检测设备是否可达。"
                          : !workbench.selection.online ? "设备离线。主机恢复后可重新连接。"
                          : !workbench.selection.paired ? "在主机上确认四位配对码，即可授权此设备。"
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
                        primary: !workbench.reconnecting && !workbench.connecting
                        enabled: workbench.appModel !== null ||
                                 (!workbench.connecting && workbench.pairingId === "" &&
                                  (workbench.reconnecting || !workbench.hasDevice || workbench.selection.online))
                        text: workbench.connecting ? "取消连接" : workbench.reconnecting ? "取消恢复"
                              : !workbench.hasDevice ? "添加设备" : !workbench.selection.online ? "设备离线"
                              : !workbench.selection.paired ? "配对"
                              : workbench.resumeIntent ? "重新连接" : "开始观看"
                        onClicked: {
                            if (workbench.connecting || workbench.reconnecting) workbench.cancelPendingConnection()
                            else if (!workbench.hasDevice) addSheet.open()
                            else if (!workbench.selection.paired) workbench.pairDevice()
                            else workbench.launchDesktop(false)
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
                placeholderText: "输入对端的 Tailscale IP，可附加端口"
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
        id: removeSheet
        objectName: "workbenchRemoveDeviceConfirm"
        property string deviceId: ""
        property string deviceName: ""
        contentItem: ColumnLayout {
            spacing: 12
            SheetTitle { text: "移除设备" }
            Note { Layout.fillWidth: true; text: "从本机列表中移除“" + removeSheet.deviceName + "”？" }
            RowLayout {
                Layout.alignment: Qt.AlignRight
                Action { text: "取消"; onClicked: removeSheet.close() }
                Action {
                    objectName: "workbenchConfirmRemoveDevice"
                    text: "移除"
                    primary: true
                    onClicked: {
                        const device = computers.workbenchDevice(removeSheet.deviceId)
                        if (device.row !== undefined && device.id === removeSheet.deviceId) {
                            computers.deleteComputer(device.row)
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
        contentItem: LocalAccessPane {
            theme: uiTheme
            active: localAccessSheet.visible
        }
    }

    Sheet {
        id: pairingSheet
        contentItem: ColumnLayout {
            spacing: 12
            SheetTitle { text: "配对设备" }
            Note { Layout.fillWidth: true; text: "在 Windows 主机的「配对设备」中输入此配对码。"; }
            Title {
                Layout.fillWidth: true
                text: workbench.pairingCode
                font.pixelSize: uiTheme.fontSize(38)
                font.letterSpacing: 8
                horizontalAlignment: Text.AlignHCenter
                color: workbench.blue
            }
            Action { Layout.alignment: Qt.AlignRight; text: "返回"; onClicked: pairingSheet.close() }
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
