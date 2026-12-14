import QtQuick
import QtQuick.Window
import QtQuick.Controls.Basic
import QtQuick.Layouts
import QtMultimedia
import JavaRemoteLocal 1.0

Window {
    id: viewer
    objectName: "JavaRemoteViewer"
    required property RemoteSession session
    required property PeerServices services
    required property TransferWindow transferWindow
    required property string peerId
    required property string peerAddress
    required property WorkbenchTheme theme
    required property DisplayGroup group
    required property RemoteWorkspace workspace
    property double connectedAt: 0
    property string hostName: ""
    property bool detailedNetwork: false
    readonly property bool controlsVisible: center.visible
    property bool toolbarCollapsed: false
    readonly property bool inFullScreen: visibility === Window.FullScreen
    readonly property bool multipleScreens: group.screens.length > 1
    property bool restoreMaximized: false
    readonly property bool singleStream: session.activeScreen.length > 0
    readonly property string selectedKey: {
        const revision = workspace.canvasSize
        return workspace.screenKey(group.selected)
    }
    readonly property bool matchesStream: !singleStream || session.activeScreen === selectedKey
    function selectTab(id) {
        if (group.selected === id) return
        videoInput.release()
        group.selected = id
    }

    function toggleFullscreen() {
        videoInput.release()
        center.close()
        if (!inFullScreen) {
            restoreMaximized = visibility === Window.Maximized
            showFullScreen()
        } else if (restoreMaximized) {
            showMaximized()
        } else {
            showNormal()
        }
        videoInput.forceActiveFocus()
    }

    property string elapsed: "00:00:00"
    required property var qualitySettings
    required property var appearanceSettings
    // Detached top-level windows should be distinguishable in Alt+Tab.
    title: {
        const revision = workspace.canvasSize
        const screen = group && workspace.groups.length > 1 ? workspace.screenLabel(group.selected) + " · " : ""
        return hostName + " · " + screen + "giantsRemote"
    }
    width: 1280
    height: 800
    minimumWidth: 800
    minimumHeight: 500
    transientParent: null
    color: theme.background
    visible: workspace.active && session.running
    Component.onCompleted: {
        // Leave room for system borders and the taskbar when opening on a scaled desktop.
        // Size only once so entering fullscreen or changing monitors cannot break restore.
        if (Screen.desktopAvailableWidth > 0)
            width = Math.max(minimumWidth, Math.min(width, Screen.desktopAvailableWidth - theme.space24))
        if (Screen.desktopAvailableHeight > 0)
            height = Math.max(minimumHeight, Math.min(height, Screen.desktopAvailableHeight - theme.space48))
        group.registerWindow(viewer)
    }
    onClosing: event => {
        event.accepted = false
        videoInput.release()
        workspace.closeGroup(group.id)
    }
    onActiveChanged: {
        if (!active) {
            videoInput.release()
            services.syncSoon()
        } else if (screenViewport.visible && !center.visible && (!activeFocusItem || activeFocusItem === contentItem)) {
            videoInput.forceActiveFocus()
        }
    }
    onVisibilityChanged: visibility => {
        if(visibility===Window.Minimized)videoInput.release()
        session.setContainerMinimized(workspace.allMinimized())
    }
    Timer {
        running: viewer.session.running && viewer.visible && toolbar.visible && viewer.visibility !== Window.Minimized
        repeat: true
        interval: 1000
        onTriggered: {
            const seconds = viewer.connectedAt ? Math.floor((Date.now() - viewer.connectedAt) / 1000) : 0
            viewer.elapsed = [Math.floor(seconds / 3600), Math.floor(seconds / 60) % 60, seconds % 60]
                            .map(value => String(value).padStart(2, "0")).join(":")
        }
    }
    component Label: Text {
        color: viewer.theme.label
        font.pixelSize: viewer.theme.bodySize
        textFormat: Text.PlainText
        wrapMode: Text.Wrap
    }
    component IconAction: JRIconButton { theme: viewer.theme }
    component Separator: Rectangle {
        implicitWidth: 1
        implicitHeight: viewer.theme.panelInset
        color: viewer.theme.separator
    }
    function foldToolbar() {
        videoInput.release()
        toolbarCollapsed = !toolbarCollapsed
        videoInput.forceActiveFocus()
    }
    function showQuality() {
        center.section = 0
        showControls()
    }
    function showControls() {
        videoInput.release()
        center.open()
    }
    function notifyTransfer() {
        fileNotice.restart()
    }
    JRToolBar {
        id: toolbar
        objectName: "remoteToolbar"
        theme: viewer.theme
        z: 1
        visible: !viewer.inFullScreen && !viewer.toolbarCollapsed
        anchors.top: parent.top
        width: parent.width
        height: theme.toolbarHeight
        padding: 0
        contentItem: RowLayout {
            spacing: toolbar.theme.space4
            Item { implicitWidth: toolbar.theme.space8 }
            JRStatusIndicator { theme: viewer.theme; online: viewer.session.connected }
            Label {
                Layout.leftMargin: toolbar.theme.space4
                Layout.maximumWidth: Math.min(viewer.width * 0.19, toolbar.theme.sidebarWidth)
                text: viewer.hostName
                font.weight: Font.DemiBold
                elide: Text.ElideRight
                wrapMode: Text.NoWrap
            }
            Separator { Layout.margins: toolbar.theme.space8 }
            Flickable {
                id: tabBar
                Layout.fillWidth: true
                Layout.minimumWidth: toolbar.theme.space48
                Layout.preferredHeight: toolbar.theme.controlHeight
                clip: true
                contentWidth: tabs.width
                contentHeight: height
                flickableDirection: Flickable.HorizontalFlick
                boundsBehavior: Flickable.StopAtBounds
                function reveal(tab) {
                    if (tab.x < contentX) contentX = tab.x
                    else if (tab.x + tab.width > contentX + width)
                        contentX = Math.max(0, tab.x + tab.width - width)
                }
                Row {
                    id: tabs
                    spacing: toolbar.theme.space4
                    Repeater {
                        model: viewer.group.screens
                        delegate: JRButton {
                            id: tab
                            required property string modelData
                            objectName: "remoteDisplayTab-" + modelData
                            theme: viewer.theme
                            width: Math.min(implicitWidth, theme.sidebarWidth, tabBar.width)
                            height: tabBar.height
                            flat: true
                            checked: viewer.group.selected === modelData
                            text: { const revision = viewer.workspace.canvasSize; return viewer.workspace.screenLabel(modelData) }
                            icon.source: "qrc:/jrc/icons/monitor.svg"
                            Accessible.description: viewer.multipleScreens ? "点击切换，拖出标签栏可在独立窗口显示" : ""
                            onClicked: { viewer.selectTab(modelData); videoInput.forceActiveFocus() }
                            onActiveFocusChanged: if (activeFocus) tabBar.reveal(tab)
                            onCheckedChanged: if (checked) tabBar.reveal(tab)
                            JRTooltip {
                                theme: viewer.theme
                                visible: touch.containsMouse && !touch.pressed
                                text: tab.text + (viewer.multipleScreens ? "  ·  拖出可分屏" : "")
                            }
                            MouseArea {
                                id: touch
                                anchors.fill: parent
                                hoverEnabled: true
                                preventStealing: true
                                property point down
                                property bool pulled: false
                                onPressed: mouse => {
                                    down = Qt.point(mouse.x,mouse.y)
                                    pulled = false
                                    viewer.selectTab(tab.modelData)
                                }
                                onReleased: if (!pulled) videoInput.forceActiveFocus()
                                onPositionChanged: mouse => {
                                    if (!pressed || pulled || !viewer.multipleScreens) return
                                    const p = mapToItem(tabBar,mouse.x,mouse.y)
                                    const gap = toolbar.theme.space12
                                    if (Math.abs(mouse.x-down.x)+Math.abs(mouse.y-down.y)>Application.styleHints.startDragDistance
                                        && (p.y < -gap || p.y > tabBar.height+gap || p.x < -gap || p.x > tabBar.width+gap)) {
                                        pulled = true
                                        const global = mapToGlobal(mouse.x,mouse.y)
                                        viewer.workspace.detach(viewer.group.id,tab.modelData,global.x,global.y)
                                    }
                                }
                            }
                        }
                    }
                }
            }
            JRIcon {
                theme: viewer.theme
                source: "qrc:/jrc/icons/wifi.svg"
                color: !viewer.session.connected ? theme.secondaryLabel
                       : viewer.session.metrics.congested ? theme.warning : theme.success
                size: theme.smallIconSize
            }
            Label {
                Layout.minimumWidth: toolbar.theme.fontSize(48)
                text: visible && viewer.session.metrics.latency >= 0 ? viewer.session.metrics.latency + " ms" : "待测"
                color: toolbar.theme.secondaryLabel
                font.pixelSize: toolbar.theme.captionSize
            }
            Label {
                Layout.minimumWidth: toolbar.theme.fontSize(58)
                text: viewer.elapsed
                color: toolbar.theme.secondaryLabel
                font.pixelSize: toolbar.theme.captionSize
            }
            Separator { Layout.margins: toolbar.theme.space8 }
            IconAction {
                objectName: "remoteModeButton"
                text: viewer.session.controlMode ? "控制模式，切换为观看模式 (F8)" : "观看模式，切换为控制模式 (F8)"
                icon.source: viewer.session.controlMode ? "qrc:/jrc/icons/mouse-pointer-2.svg" : "qrc:/jrc/icons/eye.svg"
                enabled: viewer.session.connected
                onClicked: {
                    videoInput.release()
                    viewer.session.setControl(!viewer.session.controlMode)
                    videoInput.forceActiveFocus()
                }
            }
            IconAction {
                objectName: "remoteOpenTransfers"
                text: "文件传输"
                icon.source: "qrc:/jrc/icons/clipboard.svg"
                visible: viewer.session.mayControl
                enabled: viewer.session.connected
                onClicked: {
                    videoInput.release()
                    videoInput.forceActiveFocus()
                    viewer.transferWindow.openFor(viewer.peerAddress, viewer.peerId)
                }
            }
            IconAction {
                text: "全屏展示"
                icon.source: "qrc:/jrc/icons/maximize.svg"
                onClicked: viewer.toggleFullscreen()
            }
            IconAction {
                objectName: "remoteControlCenterButton"
                text: "控制中心"
                icon.source: "qrc:/jrc/icons/sliders-horizontal.svg"
                checked: center.visible
                onClicked: viewer.showControls()
            }
            IconAction {
                objectName: "remoteCollapseToolbar"
                text: "收起工具栏"
                icon.source: "qrc:/jrc/icons/chevron-up.svg"
                onClicked: viewer.foldToolbar()
            }
            Item { implicitWidth: toolbar.theme.space4 }
        }
    }
    IconAction {
        objectName: "remoteExpandToolbar"
        z: 1
        anchors.top: parent.top
        anchors.horizontalCenter: parent.horizontalCenter
        visible: !viewer.inFullScreen && viewer.toolbarCollapsed
        text: "展开工具栏"
        icon.source: "qrc:/jrc/icons/chevron-down.svg"
        width: theme.space48
        height: theme.space24
        background: JRGlassPanel { theme: viewer.theme; radius: theme.controlRadius }
        onClicked: viewer.foldToolbar()
    }
    FloatingControls {
        z: 1
        visible: viewer.inFullScreen
        theme: viewer.theme
        onControlCenterRequested: viewer.showControls()
        onExitRequested: viewer.toggleFullscreen()
    }
    Item {
        id: pictureArea
        anchors.fill: parent
        anchors.topMargin: toolbar.visible ? toolbar.height : 0
        clip: true
        Item {
            id: screenViewport
            visible: viewer.session.connected && viewer.matchesStream && viewer.workspace.canvasSize.width > 0
            onVisibleChanged: if (visible && viewer.active && !center.visible) videoInput.forceActiveFocus()
            readonly property real scaleFactor: videoInput.sourceCrop.width>0&&videoInput.sourceCrop.height>0?
                Math.min(pictureArea.width/videoInput.sourceCrop.width,pictureArea.height/videoInput.sourceCrop.height):1
            width: videoInput.sourceCrop.width*scaleFactor
            height: videoInput.sourceCrop.height*scaleFactor
            anchors.centerIn: parent
            clip: true
            VideoOutput {
                id: video
                objectName: "remoteVideoOutput"
                x: videoInput.videoRect.x*screenViewport.scaleFactor
                y: videoInput.videoRect.y*screenViewport.scaleFactor
                width: videoInput.videoRect.width*screenViewport.scaleFactor
                height: videoInput.videoRect.height*screenViewport.scaleFactor
                fillMode: VideoOutput.Stretch
            }
            TextureSurface {
                anchors.fill: parent
                source: viewer.session.frames
                sourceCrop: videoInput.sourceCrop
            }
        }
        RemoteVideoItem {
            id: videoInput
            objectName: "remoteVideoInput"
            anchors.fill: parent
            focus: true
            session: viewer.session
            clipboardPeer: viewer.services
            videoSink: video.videoSink
            region: {
                const revision = viewer.workspace.canvasSize
                return viewer.singleStream ? Qt.rect(0,0,1,1) : viewer.workspace.screenRect(viewer.group.selected)
            }
            canvasSize: {
                const full = viewer.workspace.canvasSize
                return viewer.singleStream ? viewer.workspace.screenSize(viewer.group.selected) : full
            }
            contentRect: Qt.rect(screenViewport.x,screenViewport.y,screenViewport.width,screenViewport.height)
            controlling: screenViewport.visible && viewer.session.frames.available && viewer.session.mayControl
            readonly property bool inputFocused: controlling && activeFocus && viewer.active && viewer.visible
                                                   && viewer.visibility !== Window.Minimized && !center.visible
            routeSystemKeys: inputFocused && viewer.appearanceSettings.forwardSystemKeys
            Item {
                objectName: "remoteCursorArea"
                x: videoInput.contentRect.x
                y: videoInput.contentRect.y
                width: videoInput.contentRect.width
                height: videoInput.contentRect.height
                visible: videoInput.inputFocused && !viewer.appearanceSettings.showLocalCursor
                HoverHandler { cursorShape: Qt.BlankCursor; blocking: false }
            }
            onToggleControlRequested: viewer.session.setControl(!viewer.session.controlMode)
            onCloseRequested: viewer.close()
            onCopyRequested: {
                viewer.services.syncSoon()
                viewer.transferWindow.access.requestRemoteCopy(viewer.peerAddress, viewer.peerId)
            }
            onPasteFilesRequested: {
                if (viewer.transferWindow.paste(viewer.peerAddress, viewer.peerId)) viewer.notifyTransfer()
            }
            onPrivacyRequested: enabled => viewer.session.requestPrivacy(enabled)
        }
        Timer {
            id: layoutWait
            interval: 3000
            running: viewer.session.connected && !screenViewport.visible
        }
        ColumnLayout {
            anchors.centerIn: parent
            visible: !viewer.session.frames.available || !screenViewport.visible
            spacing: viewer.theme.space12
            Label {
                Layout.alignment: Qt.AlignHCenter
                color: viewer.theme.label
                font.pixelSize: viewer.theme.bodySize
                text: !viewer.matchesStream && viewer.session.screenLocked ? "隐私屏保护中。请先在控制中心关闭隐私屏，再切换显示屏。"
                    : !viewer.matchesStream ? "正在切换显示屏…"
                    : screenViewport.visible ? "正在接收画面…"
                    : layoutWait.running || !viewer.session.connected ? "正在获取显示屏信息…"
                    : "暂未取得显示屏布局，已暂停输入"
            }
            JRButton {
                objectName: "retryDisplayLayout"
                Layout.alignment: Qt.AlignHCenter
                theme: viewer.theme
                visible: !screenViewport.visible && viewer.matchesStream && viewer.session.connected && !layoutWait.running
                text: "重新获取"
                onClicked: {
                    layoutWait.restart()
                    viewer.services.syncSoon()
                }
            }
        }
        NetworkOverlay {
            visible: (viewer.detailedNetwork || center.previewNetwork) && screenViewport.visible && viewer.session.frames.available
            anchors.right: screenViewport.right
            anchors.bottom: screenViewport.bottom
            anchors.margins: viewer.theme.space12
            theme: viewer.theme
            session: viewer.session
            video: videoInput
            encoderKbps: viewer.services.encoderKbps
            automatic: viewer.qualitySettings.automatic
            availableWidth: screenViewport.width
            transparency: viewer.appearanceSettings.networkTransparency
        }
        TransferDropArea {
            objectName: "remoteFileDrop"
            anchors.fill: parent
            theme: viewer.theme
            enabled: viewer.session.connected && viewer.session.mayControl && !center.visible
            targetName: viewer.hostName
            submit: urls => {
                videoInput.release()
                if (!viewer.transferWindow.sendUrls(viewer.peerAddress, urls, viewer.peerId)) return false
                viewer.notifyTransfer()
                return true
            }
        }
        Timer { id: fileNotice; interval: 3000 }
        Rectangle {
            id: fileToast
            readonly property string error: viewer.transferWindow.errorText
            enabled: false
            visible: viewer.session.mayControl && (fileNotice.running || !!error)
            anchors.horizontalCenter: parent.horizontalCenter
            anchors.top: parent.top
            anchors.topMargin: viewer.theme.space16
            radius: viewer.theme.rowRadius
            color: viewer.theme.overlayBase
            border.color: viewer.theme.overlayBorder
            width: Math.min(parent.width - viewer.theme.space32, fileStatus.implicitWidth + viewer.theme.space32)
            height: fileStatus.implicitHeight + viewer.theme.space20
            Label {
                id: fileStatus
                anchors.centerIn: parent
                width: parent.width - viewer.theme.space32
                color: viewer.theme.overlayLabel
                wrapMode: Text.Wrap
                textFormat: Text.PlainText
                text: fileToast.error || "文件已加入队列，将保存到对方的接收目录。"
            }
        }
    }
    RemoteControlCenter {
        id: center
        remote: viewer
        theme: viewer.theme
        parent: Overlay.overlay
        x: parent ? parent.width - width - theme.space12 : 0
        y: toolbar.visible ? toolbar.height + theme.space8 : theme.space12
        onClosed: if (viewer.visible) videoInput.forceActiveFocus()
    }
}
