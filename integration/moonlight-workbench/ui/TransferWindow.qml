pragma ComponentBehavior: Bound

import QtQuick
import QtQuick.Controls.Basic
import QtQuick.Dialogs
import QtQuick.Layouts
import QtQuick.Window

// One window per workbench. Selection is independent of any open streaming session.
Window {
    id: panel
    objectName: "workbenchTransfers"
    required property WorkbenchTheme theme
    required property var access
    required property var devices
    title: "文件传输 · giantsRemote"
    transientParent: null
    minimumWidth: 680
    minimumHeight: Math.ceil(455 * theme.textScale)
    width: Math.max(minimumWidth, Math.min(1040, Screen.desktopAvailableWidth - 40))
    height: Math.max(minimumHeight, Math.min(780, Screen.desktopAvailableHeight - 60))
    color: theme.background
    readonly property bool compact: height < 650 || width < 840
    property bool showTasks: true

    readonly property var status: access.transferState
    readonly property var jobs: status.jobs || []
    readonly property int pendingCount: jobs.filter(job => !finished(job)).length
    readonly property string errorText: status.error || (errorTimer.running ? localError : "")
    property string localError: ""
    property string targetId: ""
    // An offline tablet or an older cached entry may be filtered out until
    // the first signed sync. Never fall back to another device in that gap.
    property string pendingAddress: ""
    readonly property var target: devices.find(device => device.id === targetId
        && (!pendingAddress || device.address === pendingAddress))
    readonly property bool tablet: !!target && target.tabletFiles === true
    readonly property bool localReady: access.state.fileReady === undefined ? !!access.state.online : !!access.state.fileReady
    readonly property string receiverInbox: (target && target.fileInbox) || ""
    readonly property bool hasInboxChoice: receiverInbox !== "" && receiverInbox !== "default"
    property bool useDefault: false
    onTargetIdChanged: {
        useDefault = false
        pendingAddress = ""
    }
    onReceiverInboxChanged: useDefault = false
    readonly property bool peerReady: !!target && !!target.online && (target.files !== false || tablet) && localReady
    readonly property bool shared: !tablet || target.tabletShare === true
    readonly property string peerKey: peerReady
        ? JSON.stringify([targetId, target.address, target.port || 0, target.certificate || "", tablet, shared]) : ""
    onPeerKeyChanged: if (localPane) localPane.selected = []
    readonly property bool localHostReady: !!access.state.online
    readonly property bool peerHostReady: !!target && !!target.host
    readonly property int proofVersion: Number((access.state.fileProofVersions || {})[targetId] || 0)
    onLocalHostReadyChanged: if (localHostReady && remotePane) remotePane.readinessChanged()
    onPeerHostReadyChanged: if (peerHostReady && remotePane) remotePane.readinessChanged()
    onProofVersionChanged: if (proofVersion && remotePane) remotePane.readinessChanged()
    readonly property string sendDirectory: remotePane.path || (tablet && shared ? "/" : "")
    readonly property bool canSend: peerReady && !remotePane.blocked
        && (!!sendDirectory || useDefault || receiverInbox !== "unavailable")
    readonly property bool canPull: peerReady && shared && !localPane.blocked
        && (!!localPane.path || !!status.inbox)
    readonly property string sendLabel: remotePane.restoring && remotePane.busy ? "正在读取远端目录…"
        : remotePane.drive ? "请进入普通文件夹"
        : remotePane.dirty ? "请先打开目标目录"
        : sendDirectory || (useDefault || receiverInbox === "default" ? "对方默认下载目录"
            : receiverInbox === "unavailable" ? "对方接收目录不可用"
            : hasInboxChoice ? "对方自定义目录" : "对方接收目录")
    readonly property string pullLabel: localPane.restoring && localPane.busy ? "正在读取本机目录…"
        : localPane.drive ? "请进入普通文件夹"
        : localPane.dirty ? "请先打开目标目录"
        : localPane.path || status.inbox || "本机接收目录不可用"
    readonly property string destination: canSend ? target.address : ""
    readonly property bool picking: filePicker.visible || folderPicker.visible || inboxPicker.visible
    property string pickedId: ""
    property string pickedInbox: ""
    property string pickedDirectory: ""
    property string pickedPeer: ""
    onVisibleChanged: if (!visible) {
        pickedDirectory = pickedPeer = pickedId = pickedInbox = ""
        errorTimer.stop()
        localError = ""
    }
    signal pairForBrowsing(string serial)

    function awaitingPairing(serial) {
        return visible && peerReady && !tablet && remotePane.authenticating && remotePane.serial === serial
    }
    function finishFilePairing(serial, error) {
        remotePane.authorized(serial, error)
    }

    Connections {
        target: panel.access
        function onTransferBrowser(page) {
            if (page.side === "local") localPane.receive(page)
            else if (page.side === "remote") remotePane.receive(page)
        }
    }

    function openFor(address, id, chooseFiles = false) {
        if (!picking) {
            const device = devices.find(peer => peer.address === address && (!id || peer.id === id))
            targetId = device ? device.id : (id || "")
            pendingAddress = !device && id ? address : ""
        }
        if (visibility === Window.Minimized) showNormal()
        else show()
        raise()
        requestActivate()
        if (chooseFiles && !picking && canSend) pick(filePicker)
    }
    function checked(ok, message) {
        if (ok) errorTimer.stop()
        else {
            localError = message
            errorTimer.restart()
        }
        return ok
    }
    // The video window can send to a different device than the one selected here.
    function routeFor(id) {
        const peer = devices.find(device => device.id === id)
        if (id === targetId && useDefault && hasInboxChoice) return "default"
        return (peer && peer.fileInbox) || ""
    }
    function pick(dialog) {
        if (picking || !canSend || (dialog === folderPicker && tablet)) return
        pickedId = targetId
        pickedInbox = routeFor(pickedId)
        pickedDirectory = sendDirectory
        pickedPeer = peerKey
        dialog.open()
    }
    function sendPicked(urls) {
        if (pickedId !== targetId || pickedPeer !== peerKey || pickedDirectory !== sendDirectory
                || (!pickedDirectory && pickedInbox !== routeFor(pickedId)))
            return checked(false, "接收设备或目录已变更，请重新选择。")
        return sendUrls(destination, urls, pickedId, pickedDirectory)
    }
    function sendUrls(address, urls, id, directory = "") {
        const peerId = id || targetId
        const inbox = directory ? "" : routeFor(peerId)
        if (inbox === "unavailable") return checked(false, "对方接收目录不可用，请在文件传输窗口选择默认下载目录。")
        return checked(!!address && access.sendFiles(address, urls, peerId, inbox, directory), "未能添加文件，请检查设备连接和所选文件。")
    }
    function paste(address, id, directory = "") {
        const peerId = id || targetId
        const inbox = directory ? "" : routeFor(peerId)
        if (inbox === "unavailable") return checked(false, "对方接收目录不可用，请在文件传输窗口选择默认下载目录。")
        return checked(!!address && access.pasteFiles(address, peerId, inbox, directory), "请先在文件资源管理器中复制文件或文件夹。")
    }
    function transferSelection(pull) {
        const source = pull ? remotePane : localPane
        if (picking || !source.interactive || !source.selected.length || !(pull ? canPull : canSend)) return
        const directory = pull ? localPane.path : sendDirectory
        const inbox = pull || directory ? "" : routeFor(targetId)
        if (checked(access.transferPaths(pull, target.address, source.selected, targetId, inbox, directory),
                    "未能添加传输任务，请检查所选文件和目标目录。")) {
            source.selected = []
            showTasks = true
        }
    }
    function action(command, id) {
        checked(access.transferAction(command, id), "操作未完成，请稍后重试。")
    }
    function finished(job) { return job.state === "completed" || job.state === "cancelled" }
    function sizeText(bytes) {
        const units = ["B", "KiB", "MiB", "GiB", "TiB", "PiB"]
        let unit = 0
        while (bytes >= 1024 && unit < units.length - 1) {
            bytes /= 1024
            ++unit
        }
        return bytes.toFixed(unit === 0 || bytes >= 100 ? 0 : 1) + " " + units[unit]
    }
    function duration(seconds) {
        if (!(seconds >= 0)) return "计算中"
        if (seconds < 60) return Math.max(1, Math.ceil(seconds)) + " 秒"
        if (seconds < 3600) return Math.floor(seconds / 60) + " 分 " + Math.floor(seconds % 60) + " 秒"
        return Math.floor(seconds / 3600) + " 小时 " + Math.floor(seconds / 60 % 60) + " 分"
    }
    Timer { id: errorTimer; interval: 4500 }
    Shortcut {
        objectName: "transferPasteShortcut"
        sequence: "Ctrl+V"
        autoRepeat: false
        enabled: panel.active && panel.canSend && !panel.picking && !localPane.editing && !remotePane.editing
        onActivated: panel.paste(panel.destination, panel.targetId, panel.sendDirectory)
    }
    FileDialog {
        id: filePicker
        objectName: "transferFileDialog"
        title: "选择要发送的文件"
        fileMode: FileDialog.OpenFiles
        onAccepted: panel.sendPicked(selectedFiles)
    }
    FolderDialog {
        id: folderPicker
        title: "选择要发送的文件夹"
        onAccepted: panel.sendPicked([selectedFolder])
    }
    FolderDialog {
        id: inboxPicker
        objectName: "transferInboxDialog"
        title: "选择本机接收目录"
        options: FolderDialog.DontResolveSymlinks
        onAccepted: panel.checked(panel.access.chooseInbox(selectedFolder), "未能更改接收目录，请稍后重试。")
    }
    component Caption: Text {
        color: panel.theme.secondaryLabel
        font.pixelSize: panel.theme.bodySize
        textFormat: Text.PlainText
        elide: Text.ElideRight
    }
    component Heading: Caption {
        font.pixelSize: panel.theme.subheadSize
        font.weight: Font.DemiBold
        color: panel.theme.label
        Accessible.role: Accessible.Heading
    }
    component Action: JRButton { theme: panel.theme }
    component Destination: Caption {
        id: destinationText
        required property string folder
        Layout.fillWidth: true
        Layout.preferredWidth: 1
        text: "保存到  " + folder
        font.pixelSize: panel.theme.captionSize
        elide: Text.ElideMiddle
        HoverHandler { id: destinationHover }
        JRTooltip {
            theme: panel.theme
            visible: destinationHover.hovered && destinationText.truncated
            text: destinationText.folder
        }
    }

    ColumnLayout {
        anchors.fill: parent
        anchors.margins: panel.compact ? panel.theme.space8 : panel.theme.space16
        spacing: panel.compact ? panel.theme.space4 : panel.theme.space8
        RowLayout {
            Layout.fillWidth: true
            spacing: panel.theme.space12
            Heading { text: "对方设备" }
            WorkbenchSelect {
                id: destinationPicker
                objectName: "transferDestination"
                theme: panel.theme
                Accessible.name: "接收设备"
                Layout.fillWidth: true
                Layout.preferredWidth: 1
                JRTooltip {
                    theme: panel.theme
                    visible: destinationPicker.hovered && !destinationPicker.popup.visible
                    text: destinationPicker.displayText
                }
                enabled: count > 0 && !panel.picking
                model: panel.devices.map(peer => peer.name + "  ·  " + peer.address + (peer.online ? "" : "  ·  离线"))
                textRole: "modelData"
                currentIndex: panel.target ? panel.devices.findIndex(peer => peer.id === panel.targetId) : -1
                displayText: currentIndex >= 0 ? currentText : panel.targetId ? "等待设备上线"
                    : count ? "选择接收设备" : "尚未添加设备"
                onActivated: index => {
                    panel.pendingAddress = ""
                    panel.targetId = panel.devices[index].id
                }
            }
            Heading { visible: inboxChoice.visible; text: "对方接收目录" }
            WorkbenchSelect {
                id: inboxChoice
                objectName: "transferRemoteInbox"
                theme: panel.theme
                visible: panel.hasInboxChoice && !panel.sendDirectory
                enabled: !panel.picking && !!panel.target && !!panel.target.online
                Accessible.name: "对方接收目录"
                model: [panel.receiverInbox === "unavailable" ? "目录不可用" : "自定义目录", "默认下载目录"]
                textRole: "modelData"
                currentIndex: panel.useDefault ? 1 : 0
                onActivated: index => panel.useDefault = index === 1
            }
        }
        RowLayout {
            Layout.fillWidth: true
            spacing: panel.theme.space8
            enabled: panel.canSend && !panel.picking
            Action {
                objectName: "transferPickFiles"
                primary: true
                text: "发送文件"
                icon.source: "qrc:/jrc/icons/plus.svg"
                onClicked: panel.pick(filePicker)
            }
            Action {
                objectName: "transferPickFolder"
                text: "发送文件夹"
                enabled: !panel.tablet
                onClicked: panel.pick(folderPicker)
            }
            Action {
                objectName: "transferPaste"
                text: "粘贴发送  Ctrl+V"
                icon.source: "qrc:/jrc/icons/clipboard.svg"
                onClicked: panel.paste(panel.destination, panel.targetId, panel.sendDirectory)
            }
        }
        Caption {
            objectName: "transferHint"
            Layout.fillWidth: true
            wrapMode: Text.Wrap
            maximumLineCount: 2
            color: panel.errorText ? panel.theme.danger : panel.theme.secondaryLabel
            text: panel.errorText || (!panel.localReady ? "本机文件服务暂不可用，请检查 Tailscale 和账号端口。"
                : !panel.target ? (panel.targetId ? "等待所选设备上线，连接后将自动打开目录。" : "请选择一台在线设备。")
                : panel.tablet && !panel.target.online ? "请在 iPad 上打开 giantsRemote 并保持在前台。"
                : !panel.target.online ? "设备离线，请确认对方已打开 giantsRemote。"
                : remotePane.drive || localPane.drive ? "请进入普通文件夹作为保存位置。返回所有磁盘可使用接收目录。"
                : remotePane.dirty || localPane.dirty ? "按回车打开输入的目录，按 Esc 恢复原路径。"
                : !panel.sendDirectory && panel.receiverInbox === "unavailable" && !panel.useDefault ? "对方接收目录不可用，请选择默认下载目录或打开其他文件夹。"
                : !panel.canSend ? "对方暂不支持接收文件。"
                : panel.tablet ? "请让 giantsRemote 在 iPad 前台运行。可发送多个文件，每次取回一个文件，暂不支持文件夹。"
                : "文件保存到另一栏打开的文件夹。停在所有磁盘时使用接收目录。也可粘贴或拖入文件。")
        }
        RowLayout {
            Layout.fillWidth: true
            Layout.fillHeight: true
            Layout.preferredHeight: 410
            spacing: panel.theme.space12
            uniformCellSizes: true
            enabled: !panel.picking
            ColumnLayout {
                Layout.fillWidth: true
                Layout.fillHeight: true
                spacing: panel.theme.space8
                TransferPane {
                    id: localPane
                    theme: panel.theme
                    Layout.fillWidth: true
                    Layout.fillHeight: true
                    side: "local"
                    scope: panel.visible && panel.localReady ? "local" : ""
                    unavailable: "本机文件服务暂不可用"
                    access: panel.access
                    tablet: panel.tablet
                    sizeLabel: panel.sizeText
                    onWarning: reason => panel.checked(false, reason)
                }
                RowLayout {
                    Layout.fillWidth: true
                    spacing: panel.theme.space8
                    Action {
                        objectName: "transferSendSelection"
                        primary: enabled
                        enabled: panel.canSend && localPane.interactive && localPane.selected.length > 0
                        text: "发送到远端"
                        icon.source: "qrc:/jrc/icons/arrow-right.svg"
                        onClicked: panel.transferSelection(false)
                    }
                    Destination { objectName: "transferSendPath"; folder: panel.sendLabel }
                }
            }
            ColumnLayout {
                Layout.fillWidth: true
                Layout.fillHeight: true
                spacing: panel.theme.space8
                TransferPane {
                    id: remotePane
                    theme: panel.theme
                    Layout.fillWidth: true
                    Layout.fillHeight: true
                    side: "remote"
                    scope: panel.visible && panel.shared ? panel.peerKey : ""
                    unavailable: !panel.target ? (panel.targetId ? "等待设备上线" : "请选择对方设备") : !panel.peerReady ? "设备暂不可用"
                        : "要浏览 iPad 文件，请在 iPad 收件箱中选择“共享给此设备”。仍可直接发送到收件箱。"
                    access: panel.access
                    peerId: panel.targetId
                    address: (panel.target && panel.target.address) || ""
                    tablet: panel.tablet
                    onPairRequired: token => panel.pairForBrowsing(token)
                    sizeLabel: panel.sizeText
                    onWarning: reason => panel.checked(false, reason)
                }
                RowLayout {
                    Layout.fillWidth: true
                    spacing: panel.theme.space8
                    Action {
                        objectName: "transferPullSelection"
                        primary: enabled
                        enabled: panel.canPull && remotePane.interactive && remotePane.selected.length > 0
                        text: "取回到本机"
                        icon.source: "qrc:/jrc/icons/arrow-left.svg"
                        onClicked: panel.transferSelection(true)
                    }
                    Destination { objectName: "transferPullPath"; folder: panel.pullLabel }
                }
            }
        }
        RowLayout {
            Layout.fillWidth: true
            spacing: panel.theme.space12
            JRIconButton {
                objectName: "transferToggleJobs"
                theme: panel.theme
                visible: panel.jobs.length > 0
                text: panel.showTasks ? "收起传输任务" : "展开传输任务"
                icon.source: panel.showTasks ? "qrc:/jrc/icons/chevron-down.svg" : "qrc:/jrc/icons/chevron-right.svg"
                onClicked: panel.showTasks = !panel.showTasks
            }
            Heading { text: panel.jobs.length ? "传输任务  " + panel.jobs.length : "暂无传输任务" }
            Caption {
                Layout.fillWidth: true
                font.pixelSize: panel.theme.captionSize
                color: panel.theme.accentLabel
                text: panel.status.limited ? "已自动限速，优先保障远控" : ""
            }
            Action {
                objectName: "transferClear"
                text: "清理已结束"
                flat: true
                enabled: panel.pendingCount < panel.jobs.length
                onClicked: panel.action("clear", "")
            }
        }
        JRGlassPanel {
            Layout.fillWidth: true
            Layout.fillHeight: true
            Layout.preferredHeight: panel.compact ? 104 : 165
            Layout.minimumHeight: panel.theme.rowHeight
            visible: panel.showTasks && panel.jobs.length > 0
            theme: panel.theme
            ListView {
                id: list
                objectName: "transferJobs"
                anchors.fill: parent
                anchors.margins: panel.theme.space8
                cacheBuffer: panel.theme.rowHeight * 6
                clip: true
                boundsBehavior: Flickable.StopAtBounds
                ScrollBar.vertical: ScrollBar {}
                // Preserve scroll position and focus when the progress snapshot changes.
                model: panel.jobs.length
                delegate: ColumnLayout {
                    id: row
                    required property int index
                    readonly property var job: panel.jobs[index] || ({})
                    readonly property bool complete: job.state === "completed"
                    readonly property bool failed: job.state === "failed"
                    readonly property bool paused: job.state === "paused"
                    readonly property bool done: panel.finished(job)
                    readonly property real fraction: complete ? 1 : job.total > 0 ? Math.min(1, job.bytes / job.total) : 0
                    readonly property string detail: ({
                        queued: "等待传输", preparing: "准备中", running: "传输中", paused: "已暂停",
                        waiting: "等待重连", failed: "失败", completed: "已完成", cancelled: "已取消"
                    })[job.state] || ""
                    width: list.width - panel.theme.space12
                    spacing: panel.theme.space8
                    RowLayout {
                        Layout.fillWidth: true
                        Layout.leftMargin: panel.theme.space8
                        Layout.topMargin: panel.theme.space4
                        spacing: panel.theme.space8
                        Caption {
                            text: row.job.tablet ? (row.job.incoming ? "来自 iPad" : "发往 iPad")
                                                : row.job.incoming ? "接收" : "发送"
                            color: row.job.incoming ? panel.theme.success : panel.theme.accentLabel
                        }
                        Caption {
                            id: fileName
                            Layout.fillWidth: true
                            Layout.preferredWidth: 1
                            color: panel.theme.label
                            font.weight: Font.DemiBold
                            text: row.job.name || ""
                            elide: Text.ElideMiddle
                            HoverHandler { id: fileHover }
                            JRTooltip {
                                theme: panel.theme
                                visible: fileHover.hovered && (fileName.truncated || !!row.job.path)
                                text: row.job.path || fileName.text
                            }
                        }
                        Caption {
                            text: row.detail + (row.job.state === "running" ? "  " + Math.floor(row.fraction * 100) + "%" : "")
                            color: row.complete ? panel.theme.success : row.failed ? panel.theme.danger
                                 : row.paused ? panel.theme.warning : panel.theme.secondaryLabel
                        }
                        Action {
                            objectName: "transferOpen-" + row.job.id
                            visible: row.complete && !!row.job.incoming
                            text: "打开位置"
                            flat: true
                            onClicked: panel.checked(panel.access.openInbox(row.job.id), "未能打开接收目录。")
                        }
                        Action {
                            visible: !row.job.tablet && !row.done && !(row.failed && row.job.incoming)
                            objectName: "transferToggle-" + row.job.id
                            text: row.failed ? "重试" : row.paused ? "继续" : "暂停"
                            onClicked: panel.action(row.failed || row.paused ? "resume" : "pause", row.job.id)
                        }
                        Action {
                            visible: !row.done
                            objectName: "transferCancel-" + row.job.id
                            flat: true
                            danger: true
                            text: "取消"
                            onClicked: panel.action("cancel", row.job.id)
                        }
                    }
                    Rectangle {
                        Layout.fillWidth: true
                        Layout.leftMargin: panel.theme.space8
                        implicitHeight: panel.theme.space4
                        radius: height / 2
                        visible: !row.done
                        color: panel.theme.track
                        Rectangle {
                            width: parent.width * row.fraction
                            height: parent.height
                            radius: parent.radius
                            color: row.failed ? panel.theme.danger : row.paused ? panel.theme.warning : panel.theme.accent
                        }
                    }
                    Caption {
                        Layout.fillWidth: true
                        Layout.leftMargin: panel.theme.space8
                        font.pixelSize: panel.theme.captionSize
                        wrapMode: Text.Wrap
                        text: (row.job.address || "") + "   ·   " + panel.sizeText(row.job.bytes || 0)
                            + (row.complete ? "" : " / " + panel.sizeText(row.job.total || 0))
                            + (row.job.state === "running" ? "   ·   " + panel.sizeText(row.job.speed || 0) + "/s"
                                + "   ·   剩余 " + panel.duration(row.job.eta) : "")
                    }
                    Caption {
                        Layout.fillWidth: true
                        Layout.leftMargin: panel.theme.space8
                        visible: !!row.job.error
                        text: row.job.error || ""
                        color: row.failed ? panel.theme.danger : panel.theme.warning
                        wrapMode: Text.Wrap
                    }
                    Rectangle {
                        Layout.fillWidth: true
                        Layout.bottomMargin: panel.theme.space4
                        implicitHeight: 1
                        color: panel.theme.separator
                        visible: row.index + 1 < list.count
                    }
                }
            }
        }
        RowLayout {
            Layout.fillWidth: true
            spacing: panel.theme.space8
            enabled: !panel.picking
            Caption {
                id: localInbox
                objectName: "transferLocalInbox"
                Layout.fillWidth: true
                Layout.preferredWidth: 1
                font.pixelSize: panel.theme.captionSize
                elide: Text.ElideMiddle
                text: panel.status.inbox ? "本机接收目录   " + panel.status.inbox
                    : panel.status.customInbox ? "接收目录不可用，请重新选择" : "本机接收目录暂不可用"
                HoverHandler { id: inboxHover }
                JRTooltip {
                    theme: panel.theme
                    visible: inboxHover.hovered && localInbox.truncated
                    text: localInbox.text
                }
            }
            Action {
                objectName: "transferChooseInbox"
                text: "更改…"
                Accessible.name: "更改本机接收目录"
                enabled: !!panel.status.inbox || !!panel.status.customInbox
                onClicked: inboxPicker.open()
            }
            Action {
                objectName: "transferResetInbox"
                text: "恢复默认"
                Accessible.name: "恢复默认接收目录"
                flat: true
                visible: !!panel.status.customInbox
                onClicked: panel.checked(panel.access.resetInbox(), "未能恢复默认接收目录。")
            }
            Action {
                objectName: "transferOpenInbox"
                text: "打开"
                Accessible.name: "打开本机接收目录"
                enabled: !!panel.status.inbox
                onClicked: panel.checked(panel.access.openInbox(""), "未能打开接收目录。")
            }
        }
    }
    TransferDropArea {
        objectName: "transferDrop"
        anchors.fill: parent
        theme: panel.theme
        enabled: panel.canSend && !panel.picking
        targetName: panel.target ? panel.target.name : ""
        submit: urls => panel.sendUrls(panel.destination, urls, panel.targetId, panel.sendDirectory)
    }
}
