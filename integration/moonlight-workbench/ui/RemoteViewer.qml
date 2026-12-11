import QtQuick
import QtQuick.Window
import QtQuick.Controls.Basic
import QtQuick.Layouts
import QtMultimedia
import QtCore
import JavaRemoteLocal 1.0
import StreamingPreferences 1.0

Window {
    id: viewer
    objectName: "JavaRemoteViewer"
    required property RemoteSession session
    required property PeerServices services
    required property WorkbenchTheme theme
    required property DisplayGroup group
    required property RemoteWorkspace workspace
    property double connectedAt: 0
    property string hostName: ""
    property bool detailedNetwork: false
    property string elapsed: "00:00:00"
    property string privacyNotice: ""
    Settings { id: qualitySettings; category: "WorkbenchQuality"; property bool automatic: false }
    title: hostName + " · JavaRemote"
    width: 1280
    height: 800
    minimumWidth: 800
    minimumHeight: 500
    transientParent: null
    color: theme.background
    visible: workspace.active && session.running
    Component.onCompleted: group.registerWindow(viewer)
    onClosing: event => {
        event.accepted = false
        videoInput.release()
        workspace.closeGroup(group.id)
    }
    onActiveChanged: if(!active){videoInput.release();services.syncSoon()}
    onVisibilityChanged: visibility => {
        if(visibility===Window.Minimized)videoInput.release()
        session.setContainerMinimized(workspace.allMinimized())
    }
    Timer {
        running: viewer.session.running
        repeat: true
        interval: 500
        onTriggered: {
            const seconds = viewer.connectedAt ? Math.floor((Date.now() - viewer.connectedAt) / 1000) : 0
            viewer.elapsed = [Math.floor(seconds / 3600), Math.floor(seconds / 60) % 60, seconds % 60]
                            .map(value => String(value).padStart(2, "0")).join(":")
        }
    }
    component Label: Text {
        color: viewer.theme.label
        font.pixelSize: viewer.theme.fontSize(13)
        textFormat: Text.PlainText
        wrapMode: Text.Wrap
    }
    component Action: GlassButton { theme: viewer.theme }
    ColumnLayout {
        anchors.fill: parent
        spacing: 0
        Rectangle {
            Layout.fillWidth: true
            implicitHeight: viewer.theme.controlHeight + 16
            color: viewer.theme.raisedSurface
            RowLayout {
                anchors.fill: parent
                anchors.margins: 8
                spacing: 12
                Label {
                    text: viewer.hostName
                    Layout.maximumWidth: 180
                    elide: Text.ElideRight
                    wrapMode: Text.NoWrap
                    font.weight: Font.DemiBold
                }
                Flickable {
                    id: tabBar
                    Layout.fillWidth: true
                    Layout.minimumWidth: 90
                    Layout.preferredWidth: 360
                    Layout.preferredHeight: viewer.theme.controlHeight
                    clip: true
                    contentWidth: tabs.width
                    contentHeight: height
                    flickableDirection: Flickable.HorizontalFlick
                    Row {
                        id: tabs
                        spacing: 4
                        Repeater {
                            model: viewer.group.screens
                            delegate: Rectangle {
                                id: tab
                                required property string modelData
                                objectName: "remoteDisplayTab-"+modelData
                                width: Math.min(220,tabLabel.implicitWidth+24)
                                height: tabBar.height
                                radius: 9
                                color: viewer.group.selected===modelData?viewer.theme.selection:"transparent"
                                Label {
                                    id: tabLabel
                                    anchors.centerIn: parent
                                    width: Math.min(196,implicitWidth)
                                    elide: Text.ElideRight
                                    wrapMode: Text.NoWrap
                                    text: { const revision=viewer.workspace.canvasSize; return viewer.workspace.screenLabel(tab.modelData) }
                                }
                                MouseArea {
                                    anchors.fill: parent
                                    preventStealing: true
                                    property point down
                                    property bool pulled: false
                                    property string draggedScreen: ""
                                    onPressed: mouse => {down=Qt.point(mouse.x,mouse.y);pulled=false;draggedScreen=tab.modelData;viewer.group.selected=draggedScreen}
                                    onPositionChanged: mouse => {
                                        if(!pressed||pulled)return
                                        const p=mapToItem(tabBar,mouse.x,mouse.y)
                                        if(Math.abs(mouse.x-down.x)+Math.abs(mouse.y-down.y)>18&&(p.y < -12||p.y>tabBar.height+12||p.x < -12||p.x>tabBar.width+12)) {
                                            pulled=true
                                            const global=mapToGlobal(mouse.x,mouse.y)
                                            viewer.workspace.detach(viewer.group.id,draggedScreen,global.x,global.y)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
                Label {
                    text: viewer.session.metrics.latency >= 0 ? viewer.session.metrics.latency + " ms" : "延迟 —"
                    color: viewer.theme.secondaryLabel
                }
                Label { text: viewer.elapsed; color: viewer.theme.secondaryLabel }
                Item { Layout.fillWidth: true }
                Action {
                    text: viewer.session.controlMode ? "控制模式" : "观看模式"
                    onClicked: viewer.session.setControl(!viewer.session.controlMode)
                }
                Action {
                    objectName: "remoteControlCenterButton"
                    text: "控制中心"
                    onClicked: center.open()
                }
            }
        }
        Item {
            id: pictureArea
            Layout.fillWidth: true
            Layout.fillHeight: true
            clip: true
            Item {
                id: screenViewport
                readonly property real scaleFactor: videoInput.sourceCrop.width>0&&videoInput.sourceCrop.height>0?
                    Math.min(pictureArea.width/videoInput.sourceCrop.width,pictureArea.height/videoInput.sourceCrop.height):1
                width: videoInput.sourceCrop.width*scaleFactor
                height: videoInput.sourceCrop.height*scaleFactor
                anchors.centerIn: parent
                clip: true
                VideoOutput {
                    id: video
                    objectName: "remoteVideoOutput"
                    x: -videoInput.sourceCrop.x*screenViewport.scaleFactor
                    y: -videoInput.sourceCrop.y*screenViewport.scaleFactor
                    width: videoInput.frameSize.width*screenViewport.scaleFactor
                    height: videoInput.frameSize.height*screenViewport.scaleFactor
                    fillMode: VideoOutput.Stretch
                }
            }
            RemoteVideoItem {
                id: videoInput
                objectName: "remoteVideoInput"
                anchors.fill: parent
                session: viewer.session
                videoSink: video.videoSink
                region: { const revision=viewer.workspace.canvasSize; return viewer.workspace.screenRect(viewer.group.selected) }
                canvasSize: viewer.workspace.canvasSize
                contentRect: Qt.rect(screenViewport.x,screenViewport.y,screenViewport.width,screenViewport.height)
                controlling: viewer.session.controlMode
                onToggleControlRequested: viewer.session.setControl(!viewer.session.controlMode)
                onCloseRequested: viewer.close()
                onCopyRequested: viewer.services.syncSoon()
                onPrivacyRequested: enabled => viewer.session.requestPrivacy(enabled)
            }
            Label {
                anchors.centerIn: parent
                visible: !viewer.session.frames.available
                text: "正在接收画面…"
            }
        }
        Rectangle {
            Layout.fillWidth: true
            implicitHeight: networkText.implicitHeight + 20
            visible: viewer.detailedNetwork
            color: viewer.theme.surface
            Label {
                id: networkText
                anchors.fill: parent
                anchors.margins: 10
                text: "往返延迟 " + (viewer.session.metrics.latency >= 0 ? viewer.session.metrics.latency + " ms" : "—")
                      + "  ·  延迟波动 " + (viewer.session.metrics.jitter >= 0 ? viewer.session.metrics.jitter + " ms" : "—")
                      + "  ·  视频包 " + viewer.session.metrics.packets
                      + "  ·  FEC 恢复失败 " + viewer.session.metrics.lost
                      + "\n接收画面 " + videoInput.frameSize.width + " × " + videoInput.frameSize.height
                      + "  ·  接收帧率 " + viewer.session.frames.receivedFps.toFixed(1) + " 帧/秒"
            }
        }
    }
    Popup {
        id: center
        objectName: "remoteControlCenter"
        parent: Overlay.overlay
        popupType: Popup.Window
        x: parent ? parent.width - width - 12 : 0
        y: viewer.theme.controlHeight + 20
        width: Math.min(460, viewer.width - 24)
        padding: 20
        modal: true
        focus: true
        closePolicy: Popup.CloseOnEscape | Popup.CloseOnPressOutside
        property int section: 0
        onOpened: {
            resolution.currentIndex = StreamingPreferences.height === 720 ? 0 : StreamingPreferences.height === 1080 ? 1 : 2
            frameRate.currentIndex = [30,60,90,144].indexOf(StreamingPreferences.fps)
            bitrate.value = StreamingPreferences.bitrateKbps / 1000
            trueColor.checked = StreamingPreferences.enableYUV444
            hdr.checked = StreamingPreferences.enableHdr
            regularColor.checked = !trueColor.checked && !hdr.checked
            automatic.checked = qualitySettings.automatic
        }
        background: Rectangle {
            radius: viewer.theme.panelRadius
            color: viewer.theme.raisedSurface
            border.width: 1
            border.color: viewer.theme.separator
        }
        contentItem: ColumnLayout {
            spacing: 14
            RowLayout {
                Repeater {
                    model: ["画质", "安全", "更多"]
                    delegate: Action {
                        required property int index
                        required property string modelData
                        text: modelData
                        primary: center.section === index
                        onClicked: center.section = index
                    }
                }
            }
            ColumnLayout {
                visible: center.section === 0
                Layout.fillWidth: true
                spacing: 10
                Label { text: "画质"; font.weight: Font.DemiBold }
                CheckBox {
                    id: automatic
                    text: "自动（按分辨率与帧率匹配）"
                    palette.windowText: viewer.theme.label
                }
                RowLayout {
                    Layout.fillWidth: true
                    Repeater {
                        model: [{label:"原画 30M",rate:30},{label:"超清 14M",rate:14},{label:"高清 8M",rate:8}]
                        delegate: Action {
                            required property var modelData
                            text: modelData.label
                            primary: !automatic.checked && bitrate.value === modelData.rate
                            onClicked: { automatic.checked=false;bitrate.value = modelData.rate }
                        }
                    }
                }
                RowLayout {
                    Layout.fillWidth: true
                    Label { text: "分辨率"; Layout.fillWidth: true }
                    WorkbenchSelect { id: resolution; theme: viewer.theme; model: ["720p", "1080p", "1440p（2K）"] }
                }
                RowLayout {
                    Layout.fillWidth: true
                    Label { text: "帧率"; Layout.fillWidth: true }
                    WorkbenchSelect { id: frameRate; theme: viewer.theme; model: ["30 帧", "60 帧", "90 帧", "144 帧"] }
                }
                Label { text: "自定义码率  " + bitrate.value.toFixed(1) + " Mbps" }
                Slider { id: bitrate; Layout.fillWidth: true; from: 2; to: 100; stepSize: 0.5; enabled: !automatic.checked }
                ButtonGroup { id: colorModes }
                RowLayout {
                    RadioButton { id: regularColor; text: "常规色彩"; checked: true; ButtonGroup.group: colorModes; palette.windowText: viewer.theme.label }
                    RadioButton { id: trueColor; text: "真彩"; ButtonGroup.group: colorModes; palette.windowText: viewer.theme.label }
                    RadioButton { id: hdr; text: "HDR"; ButtonGroup.group: colorModes; palette.windowText: viewer.theme.label }
                }
                Label {
                    Layout.fillWidth: true
                    text: "实际帧率与色彩能力取决于两端硬件。应用画质后会重新连接远控窗口。"
                    color: viewer.theme.secondaryLabel
                }
                Action {
                    objectName: "remoteApplyQuality"
                    Layout.alignment: Qt.AlignRight
                    text: "应用并重新连接"
                    primary: true
                    onClicked: {
                        StreamingPreferences.width = [1280,1920,2560][resolution.currentIndex]
                        StreamingPreferences.height = [720,1080,1440][resolution.currentIndex]
                        StreamingPreferences.fps = [30,60,90,144][Math.max(0,frameRate.currentIndex)]
                        qualitySettings.automatic=automatic.checked
                        StreamingPreferences.bitrateKbps = automatic.checked?
                            StreamingPreferences.getDefaultBitrate(StreamingPreferences.width,StreamingPreferences.height,StreamingPreferences.fps,trueColor.checked):Math.round(bitrate.value * 1000)
                        StreamingPreferences.enableYUV444 = trueColor.checked
                        StreamingPreferences.enableHdr = hdr.checked
                        StreamingPreferences.save()
                        center.close()
                        viewer.session.restart()
                    }
                }
            }
            ColumnLayout {
                visible: center.section === 1
                Layout.fillWidth: true
                Label { text: "隐私屏"; font.weight: Font.DemiBold }
                Label {
                    Layout.fillWidth: true
                    text: "同一账号会话可以直接使用隐私屏。本机可随时通过紧急解除快捷键关闭。"
                    color: viewer.theme.secondaryLabel
                }
                Switch {
                    id: privacySwitch
                    readonly property string actualPhase: viewer.services.privacy.phase || "unknown"
                    text: !viewer.services.privacy.authorized ? "隐私屏尚未就绪" :
                        ({on:"已开启",off:"已关闭",starting:"正在开启",stopping:"正在关闭",failed:"开启失败",unknown:"等待状态确认"})[actualPhase] || "等待状态确认"
                    palette.windowText: viewer.theme.label
                    checked: actualPhase === "on"
                    enabled: !!viewer.services.privacy.authorized && (actualPhase==="on" || actualPhase==="off" || actualPhase==="failed")
                    onClicked: {
                        const desired=checked
                        viewer.privacyNotice=viewer.session.requestPrivacy(desired)?"请求已发送，等待对方确认实际状态。":"请求未发送，请确认连接正常。"
                        checked=Qt.binding(function(){return privacySwitch.actualPhase==="on"})
                    }
                }
                Label { Layout.fillWidth: true; text: viewer.privacyNotice }
            }
            ColumnLayout {
                visible: center.section === 2
                Layout.fillWidth: true
                Label { Layout.fillWidth: true; text: viewer.services.clipboardStatus }
                CheckBox {
                    text: "显示详细网络状态"
                    checked: viewer.detailedNetwork
                    palette.windowText: viewer.theme.label
                    onToggled: viewer.detailedNetwork = checked
                }
            }
        }
    }
}
