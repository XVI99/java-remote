import QtQuick
import QtQuick.Controls.Basic
import QtQuick.Layouts
import StreamingPreferences 1.0

// Keep the panel in the viewer scene. No native popup window or video texture copy.
JRPopover {
    id: center
    objectName: "remoteControlCenter"
    required property Window remote
    property int section: 0
    readonly property bool previewNetwork: visible && section === 2 && panelTransparency.pressed
    readonly property var session: remote.session
    readonly property var services: remote.services
    width: Math.min(remote.width - theme.space24, theme.controlCenterWidth)
    height: Math.min(contentColumn.implicitHeight + topPadding + bottomPadding, remote.height - y - theme.space12)
    padding: theme.space16
    modal: true
    dim: false
    focus: true
    popupType: Popup.Item
    closePolicy: Popup.CloseOnEscape | Popup.CloseOnPressOutside

    component Caption: Text {
        color: center.theme.secondaryLabel
        font.pixelSize: center.theme.captionSize
        textFormat: Text.PlainText
        wrapMode: Text.Wrap
    }
    component Body: Caption {
        color: center.theme.label
        font.pixelSize: center.theme.bodySize
    }
    component Divider: Rectangle {
        Layout.fillWidth: true
        implicitHeight: 1
        color: center.theme.separator
    }

    // Both independent windows observe the same in-flight format request.
    readonly property var live: services.liveFormat
    readonly property bool changing: live.pending
    property string changeError: ""
    property bool automatic: false
    property bool pendingRate: false
    property bool rateQueued: false
    readonly property int rateKbps: Math.round(bitrate.value * 1000)
    readonly property bool sizeChanged: [720,1080,1440][resolution.currentIndex] !== StreamingPreferences.height
        || [30,60,90,144][frameRate.currentIndex] !== StreamingPreferences.fps
    readonly property bool colorChanged: (colorMode.currentIndex === 1) !== StreamingPreferences.enableYUV444
        || (colorMode.currentIndex === 2) !== StreamingPreferences.enableHdr
    readonly property bool needsReconnect: pendingRate || colorChanged || (!live.supported && sizeChanged)
    readonly property string rangeLabel: (session.liveBitrateMinimum / 1000).toFixed(1)
        + " – " + (session.liveBitrateLimit / 1000).toFixed(1) + " Mbps"

    function syncSelection() {
        const height = changing ? live.height : StreamingPreferences.height
        const fps = changing ? live.fps : StreamingPreferences.fps
        resolution.currentIndex = [720,1080,1440].indexOf(height)
        frameRate.currentIndex = [30,60,90,144].indexOf(fps)
    }
    function chooseFormat() {
        if (!session.connected || !live.supported) return
        changeError = ""
        const height = [720,1080,1440][resolution.currentIndex]
        const fps = [30,60,90,144][frameRate.currentIndex]
        const budget = automatic ? StreamingPreferences.getDefaultBitrate(
            height * 16 / 9, height, fps, StreamingPreferences.enableYUV444) : 0
        if (!services.setVideoFormat(height, fps, session.activeScreen, budget)) {
            changeError = "显示器状态已变化，请稍后重试"
            syncSelection()
        }
    }
    onChangingChanged: if (visible && live.supported) syncSelection()
    onAboutToShow: {
        changeError = ""
        syncSelection()
        bitrate.value = StreamingPreferences.bitrateKbps / 1000
        colorMode.currentIndex = StreamingPreferences.enableHdr ? 2 : StreamingPreferences.enableYUV444 ? 1 : 0
        automatic = remote.qualitySettings.automatic
        pendingRate = false
        scroller.contentY = 0
    }
    onSectionChanged: scroller.contentY = 0
    onAboutToHide: {
        if (rateQueued) applyLiveRate()
    }

    function saveRate() {
        const prefs = StreamingPreferences
        const target = automatic ? prefs.getDefaultBitrate(prefs.width,prefs.height,prefs.fps,prefs.enableYUV444) : rateKbps
        remote.qualitySettings.automatic = automatic
        prefs.bitrateKbps = target
        prefs.save()
    }
    function applyLiveRate() {
        throttle.stop()
        rateQueued = false
        pendingRate = !session.setLiveBitrate(rateKbps, automatic)
        // Persist only the final position. Intermediate drag events are coalesced in memory.
        if (!pendingRate && !bitrate.pressed) saveRate()
    }
    function manualRate(mbps) {
        automatic = false
        bitrate.value = mbps
        applyLiveRate()
    }
    function applyFormat() {
        if (!session.connected || !needsReconnect) return
        rateQueued = false
        throttle.stop()
        StreamingPreferences.width = [1280,1920,2560][resolution.currentIndex]
        StreamingPreferences.height = [720,1080,1440][resolution.currentIndex]
        StreamingPreferences.fps = [30,60,90,144][Math.max(0,frameRate.currentIndex)]
        StreamingPreferences.enableYUV444 = colorMode.currentIndex === 1
        StreamingPreferences.enableHdr = colorMode.currentIndex === 2
        saveRate()
        close()
        session.restart()
    }
    Timer {
        id: throttle
        interval: 180
        onTriggered: if (center.rateQueued) center.applyLiveRate()
    }

    contentItem: Flickable {
        id: scroller
        interactive: !panelTransparency.pressed
        contentHeight: contentColumn.implicitHeight
        contentWidth: width
        boundsBehavior: Flickable.StopAtBounds
        clip: true
        ScrollBar.vertical: ScrollBar {
            policy: ScrollBar.AsNeeded
            // The bar is over the content. An invisible track must not eat slider endpoints.
            interactive: false
            enabled: false
            width: center.theme.space4
            contentItem: Rectangle { radius: width / 2; color: center.theme.track }
            background: null
        }
        ColumnLayout {
            id: contentColumn
            width: scroller.width
            spacing: center.theme.space12
            RowLayout {
                Layout.fillWidth: true
                spacing: center.theme.space8
                Body {
                    Layout.fillWidth: true
                    text: "控制中心"
                    font.weight: Font.DemiBold
                    font.pixelSize: center.theme.titleSize
                }
                JRButton {
                    objectName: "remoteToggleFullscreen"
                    theme: center.theme
                    flat: true
                    text: center.remote.inFullScreen ? "退出全屏" : "全屏展示"
                    icon.source: center.remote.inFullScreen ? "qrc:/jrc/icons/minimize.svg" : "qrc:/jrc/icons/maximize.svg"
                    onClicked: center.remote.toggleFullscreen()
                }
                JRIconButton {
                    theme: center.theme
                    icon.source: "qrc:/jrc/icons/x.svg"
                    text: "关闭控制中心"
                    onClicked: center.close()
                }
            }
            WorkbenchSelect {
                visible: center.remote.inFullScreen && center.remote.multipleScreens
                Layout.fillWidth: true
                theme: center.theme
                Accessible.name: "显示器"
                model: center.remote.group.screens.map(id => center.remote.workspace.screenLabel(id))
                currentIndex: center.remote.group.screens.indexOf(center.remote.group.selected)
                onActivated: index => { center.remote.group.selected = center.remote.group.screens[index]; center.close() }
            }
            JRSegmentedControl {
                objectName: "remoteSections"
                Layout.fillWidth: true
                theme: center.theme
                model: ["画质", "安全", "更多"]
                currentIndex: center.section
                onActivated: index => center.section = index
            }
            ColumnLayout {
                visible: center.section === 0
                Layout.fillWidth: true
                spacing: center.theme.space8
                RowLayout {
                    Layout.fillWidth: true
                    JRIcon { theme: center.theme; source: "qrc:/jrc/icons/gauge.svg"; color: theme.accentLabel }
                    Body {
                        text: "自动调整码率"
                        font.weight: Font.Medium
                        Layout.fillWidth: true
                    }
                    JRSwitch {
                        id: autoRate
                        objectName: "remoteAutomatic"
                        theme: center.theme
                        Accessible.name: "根据网络自动调整码率"
                        checked: center.automatic
                        enabled: center.session.connected && !center.changing
                        onClicked: {
                            center.automatic = checked
                            if (!checked && center.session.liveBitrateSupported) {
                                const ratio = center.session.metrics.ratePermille || 1000
                                bitrate.value = Math.min(100, Math.max(1, center.session.liveBitrateLimit * ratio / 1000000))
                            }
                            center.applyLiveRate()
                        }
                    }
                }
                JRSegmentedControl {
                    objectName: "remoteRatePresets"
                    enabled: center.session.connected && !center.changing
                    Layout.fillWidth: true
                    theme: center.theme
                    model: ["高清 8M", "超清 14M", "原画 30M"]
                    currentIndex: center.automatic ? -1 : [8,14,30].indexOf(bitrate.value)
                    onActivated: index => center.manualRate([8,14,30][index])
                }
                RowLayout {
                    Layout.fillWidth: true
                    Body {
                        Layout.fillWidth: true
                        text: center.automatic ? "编码目标" : "自定义码率"
                    }
                    Body {
                        font.weight: Font.DemiBold
                        color: center.theme.accentLabel
                        text: !center.automatic ? bitrate.value.toFixed(1) + " Mbps" :
                              center.services.encoderKbps > 0 ? (center.services.encoderKbps / 1000).toFixed(1) + " Mbps" : "等待反馈"
                    }
                }
                JRSlider {
                    id: bitrate
                    objectName: "remoteBitrate"
                    theme: center.theme
                    Accessible.name: "手动码率，单位 Mbps"
                    Layout.fillWidth: true
                    from: 1
                    to: 100
                    stepSize: 0.5
                    enabled: center.session.connected && !center.changing
                    onMoved: {
                        center.automatic = false
                        center.rateQueued = true
                        if (!throttle.running) throttle.start()
                    }
                    onPressedChanged: if (!pressed && !center.automatic) center.applyLiveRate()
                }
                Caption {
                    Layout.fillWidth: true
                    text: center.session.liveBitrateSupported ? "实时调节范围  " + center.rangeLabel :
                          center.session.connected ? "对端暂未提供实时调节能力" : "等待连接"
                }
                Divider {}
                RowLayout {
                    Layout.fillWidth: true
                    spacing: center.theme.space12
                    ColumnLayout {
                        Layout.fillWidth: true
                        Layout.preferredWidth: 1
                        spacing: center.theme.space4
                        Caption { text: "分辨率" }
                        WorkbenchSelect {
                            id: resolution
                            objectName: "remoteResolution"
                            theme: center.theme
                            Accessible.name: "分辨率"
                            Layout.fillWidth: true
                            model: ["720p", "1080p", "1440p (2K)"]
                            onActivated: center.chooseFormat()
                        }
                    }
                    ColumnLayout {
                        Layout.fillWidth: true
                        Layout.preferredWidth: 1
                        spacing: center.theme.space4
                        Caption { text: "帧率" }
                        WorkbenchSelect {
                            id: frameRate
                            objectName: "remoteFrameRate"
                            theme: center.theme
                            Accessible.name: "帧率"
                            Layout.fillWidth: true
                            model: ["30 FPS", "60 FPS", "90 FPS", "144 FPS"]
                            onActivated: center.chooseFormat()
                        }
                    }
                }
                JRSegmentedControl {
                    id: colorMode
                    Layout.fillWidth: true
                    theme: center.theme
                    Accessible.name: "色彩"
                    model: ["常规色彩", "真彩", "HDR"]
                    onActivated: index => currentIndex = index
                }
                RowLayout {
                    Layout.fillWidth: true
                    Layout.minimumHeight: center.theme.primaryHeight
                    spacing: center.theme.space8
                    Caption {
                        objectName: "remoteQualityHint"
                        Layout.fillWidth: true
                        color: center.needsReconnect ? center.theme.warning : center.theme.secondaryLabel
                        text: center.pendingRate ? (center.session.liveBitrateSupported ? "超出实时范围，需重新连接" : "对端需要重新连接才能调节") :
                              center.colorChanged ? "更改色彩格式需重新连接" :
                              !center.live.supported ? "对端未提供实时画质切换，升级两端后可用" :
                              center.changeError || center.live.message || "分辨率与帧率更改后实时生效"
                    }
                    JRButton {
                        objectName: "remoteApplyQuality"
                        theme: center.theme
                        text: "重新连接"
                        visible: center.needsReconnect
                        enabled: visible && center.session.connected && !center.changing
                        primary: true
                        onClicked: center.applyFormat()
                    }
                }
            }
            ColumnLayout {
                visible: center.section === 1
                Layout.fillWidth: true
                spacing: center.theme.space12
                JRSettingsRow {
                    theme: center.theme
                    title: "被控端隐私屏"
                    description: privacySwitch.statusText
                    JRSwitch {
                        id: privacySwitch
                        objectName: "remotePrivacySwitch"
                        theme: center.theme
                        Accessible.name: "被控端隐私屏"
                        Accessible.description: statusText
                        readonly property var stateReport: center.services.privacy
                        readonly property string phase: stateReport.phase || "unknown"
                        readonly property bool authorized: stateReport.authorized === true
                        readonly property bool available: stateReport.authorized !== undefined && !stateReport.stale
                        property string notice: ""
                        readonly property string statusText: {
                            if (!center.session.connected) return "等待远程连接"
                            if (!center.session.mayControl) return "观看模式下不可更改"
                            if (stateReport.stale) return "对端状态已过期，正在重试"
                            if (stateReport.unsupported) return "对端未提供隐私屏功能"
                            if (!available) return "正在获取对端状态"
                            if (!authorized) return "对端尚未授权本次连接"
                            if (privacyTimeout.running) return "等待对端确认"
                            return ({on:"已开启",off:"已关闭",starting:"正在开启",stopping:"正在关闭",failed:"开启失败"})[phase]
                                || "已授权，等待对端确认遮挡状态"
                        }
                        enabled: center.session.mayControl && available && authorized && !privacyTimeout.running
                                 && (phase === "on" || phase === "off" || phase === "failed")
                        checked: available && authorized && phase === "on"
                        onPhaseChanged: { privacyTimeout.stop(); notice = "" }
                        onAuthorizedChanged: { privacyTimeout.stop(); notice = "" }
                        onClicked: {
                            const sent = center.session.requestPrivacy(checked)
                            // A sent command alone is never evidence that the physical displays are covered.
                            checked = Qt.binding(() => available && authorized && phase === "on")
                            notice = sent ? "" : "请求发送失败，请检查连接。"
                            if (sent) privacyTimeout.restart()
                        }
                        Timer {
                            id: privacyTimeout
                            interval: 6000
                            onTriggered: privacySwitch.notice = "对端未确认，请核对当前状态后重试。"
                        }
                    }
                }
                Divider {}
                Caption {
                    Layout.fillWidth: true
                    text: "开启后，被控电脑的实体屏幕会被遮挡，远控画面仍可见。"
                }
                Caption {
                    Layout.fillWidth: true
                    visible: text.length > 0
                    color: center.theme.warning
                    text: privacySwitch.notice || (privacySwitch.stateReport.unsupported ? "请检查对端 giantsRemote 版本。" :
                        privacySwitch.available && !privacySwitch.authorized ?
                        "请确认被控电脑已解锁，使用一至两块未旋转的实体屏幕。若已在被控电脑紧急解除，请重新连接。" :
                        privacySwitch.phase === "failed" ? "请在被控电脑查看本机状态并检查显示器配置。" : "")
                }
                JRSettingsRow {
                    theme: center.theme
                    title: "在被控电脑上紧急解除"
                    description: "Ctrl + Alt + Shift + F9"
                    JRIcon { theme: center.theme; source: "qrc:/jrc/icons/keyboard.svg"; color: theme.secondaryLabel }
                }
            }
            ColumnLayout {
                visible: center.section === 2
                Layout.fillWidth: true
                spacing: center.theme.space8
                JRSettingsRow {
                    theme: center.theme
                    title: "显示详细网络状态"
                    description: "悬浮在画面右下角，不影响鼠标操作"
                    JRSwitch {
                        objectName: "remoteNetworkToggle"
                        Accessible.name: "显示详细网络状态"
                        theme: center.theme
                        checked: center.remote.detailedNetwork
                        onClicked: center.remote.detailedNetwork = checked
                    }
                }
                RowLayout {
                    Layout.fillWidth: true
                    Body { Layout.fillWidth: true; text: "背景透明度" }
                    Body {
                        color: center.theme.accentLabel
                        text: Math.round(panelTransparency.value) + "%"
                    }
                }
                JRSlider {
                    id: panelTransparency
                    theme: center.theme
                    objectName: "remoteNetworkTransparency"
                    Accessible.name: "网络状态背景透明度"
                    Layout.fillWidth: true
                    from: 0
                    to: 100
                    stepSize: 1
                    live: true
                    snapMode: Slider.SnapAlways
                    value: center.remote.appearanceSettings.networkTransparency
                    onMoved: center.remote.appearanceSettings.networkTransparency = Math.round(value)
                }
                Caption {
                    Layout.fillWidth: true
                    color: center.theme.secondaryLabel
                    text: center.remote.detailedNetwork ? "0% 为实色背景，100% 只显示文字。"
                           : "拖动可预览。开启详细网络状态后常驻显示。"
                }
                Divider {}
                JRSettingsRow {
                    theme: center.theme
                    title: "同步剪贴板"
                    description: center.services.clipboardStatus + (center.services.clipboardEnabled && center.session.mayControl ? "\n控制期间后台也会同步" : "")
                    JRSwitch {
                        objectName: "remoteClipboardSync"
                        theme: center.theme
                        Accessible.name: "同步文本、图片和富文本"
                        checked: center.services.clipboardEnabled
                        enabled: center.session.mayControl
                        onClicked: center.services.clipboardEnabled = checked
                    }
                }
                Divider {}
                JRSettingsRow {
                    theme: center.theme
                    title: "转发系统快捷键"
                    description: "Win、Alt 组合键和截屏键。按 F8 切换观看模式。"
                    JRSwitch {
                        theme: center.theme
                        Accessible.name: "转发系统快捷键"
                        checked: center.remote.appearanceSettings.forwardSystemKeys
                        onClicked: center.remote.appearanceSettings.forwardSystemKeys = checked
                    }
                }
                JRSettingsRow {
                    theme: center.theme
                    title: "显示本机光标"
                    description: "远端光标不可见时可开启"
                    JRSwitch {
                        theme: center.theme
                        Accessible.name: "显示本机光标"
                        checked: center.remote.appearanceSettings.showLocalCursor
                        onClicked: center.remote.appearanceSettings.showLocalCursor = checked
                    }
                }
            }
        }
    }
}
