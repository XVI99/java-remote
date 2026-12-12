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
    minimumWidth: 540
    minimumHeight: 420
    width: Math.max(minimumWidth, Math.min(720, Screen.desktopAvailableWidth - 40))
    height: Math.max(minimumHeight, Math.min(560, Screen.desktopAvailableHeight - 60))
    color: theme.background

    readonly property var status: access.transferState
    readonly property var jobs: status.jobs || []
    readonly property int pendingCount: jobs.filter(job => !finished(job)).length
    readonly property string errorText: status.error || (errorTimer.running ? localError : "")
    property string localError: ""
    property string targetId: ""
    readonly property var target: devices.find(device => device.id === targetId)
    readonly property bool localReady: access.state.fileReady === undefined ? !!access.state.online : !!access.state.fileReady
    readonly property bool canSend: !!target && !!target.online && target.files !== false && localReady
    readonly property string destination: canSend ? target.address : ""
    readonly property bool picking: filePicker.visible || folderPicker.visible

    function openFor(address, id) {
        if (!picking) {
            const device = devices.find(peer => peer.address === address && (!id || peer.id === id))
            targetId = device ? device.id : ""
        }
        if (visibility === Window.Minimized) showNormal()
        else show()
        raise()
        requestActivate()
    }
    function checked(ok, message) {
        if (ok) errorTimer.stop()
        else {
            localError = message
            errorTimer.restart()
        }
        return ok
    }
    function sendUrls(address, urls, id) {
        return checked(!!address && access.sendFiles(address, urls, id || targetId), "未能添加文件，请检查设备连接和所选文件。")
    }
    function paste(address, id) {
        return checked(!!address && access.pasteFiles(address, id || targetId), "请先在文件资源管理器中复制文件或文件夹。")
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
        sequence: "Ctrl+V"
        autoRepeat: false
        enabled: panel.active && panel.canSend && !panel.picking
        onActivated: panel.paste(panel.destination)
    }
    FileDialog {
        id: filePicker
        title: "选择要发送的文件"
        fileMode: FileDialog.OpenFiles
        onAccepted: panel.sendUrls(panel.destination, selectedFiles)
    }
    FolderDialog {
        id: folderPicker
        title: "选择要发送的文件夹"
        onAccepted: panel.sendUrls(panel.destination, [selectedFolder])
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

    ColumnLayout {
        anchors.fill: parent
        anchors.margins: panel.theme.space20
        spacing: panel.theme.space12
        RowLayout {
            Layout.fillWidth: true
            spacing: panel.theme.space12
            Heading { text: "发送到" }
            WorkbenchSelect {
                id: destinationPicker
                objectName: "transferDestination"
                theme: panel.theme
                Accessible.name: "接收设备"
                Layout.fillWidth: true
                enabled: count > 0 && !panel.picking
                model: panel.devices.map(peer => peer.name + "  ·  " + peer.address + (peer.online ? "" : "  ·  离线"))
                textRole: "modelData"
                currentIndex: panel.devices.findIndex(peer => peer.id === panel.targetId)
                displayText: currentIndex < 0 ? (count ? "选择接收设备" : "尚未添加设备") : currentText
                onActivated: index => panel.targetId = panel.devices[index].id
            }
            Action {
                objectName: "transferOpenInbox"
                text: "打开接收目录"
                enabled: !!panel.status.inbox
                onClicked: panel.access.openInbox()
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
                onClicked: filePicker.open()
            }
            Action {
                objectName: "transferPickFolder"
                text: "发送文件夹"
                onClicked: folderPicker.open()
            }
            Action {
                objectName: "transferPaste"
                text: "粘贴发送  Ctrl+V"
                icon.source: "qrc:/jrc/icons/clipboard.svg"
                onClicked: panel.paste(panel.destination)
            }
        }
        Caption {
            Layout.fillWidth: true
            wrapMode: Text.Wrap
            maximumLineCount: 2
            color: panel.errorText ? panel.theme.danger : panel.theme.secondaryLabel
            text: panel.errorText || (!panel.localReady ? "本机文件服务暂不可用，请检查 Tailscale 和账号端口。"
                : !panel.target ? "请选择一台在线设备。"
                : !panel.target.online ? "设备离线，请确认对方已打开 giantsRemote。"
                : "也可将文件或文件夹拖到此窗口。文件将保存到对方的接收目录。")
        }
        RowLayout {
            Layout.fillWidth: true
            spacing: panel.theme.space12
            Heading { text: "全部任务" + (panel.jobs.length ? "  " + panel.jobs.length : "") }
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
            theme: panel.theme
            Caption {
                anchors.centerIn: parent
                visible: panel.jobs.length === 0
                text: "暂无发送或接收任务"
            }
            ListView {
                id: list
                objectName: "transferJobs"
                anchors.fill: parent
                anchors.margins: panel.theme.space8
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
                            text: row.job.incoming ? "接收" : "发送"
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
                            visible: !row.done && !(row.failed && row.job.incoming)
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
        Caption {
            Layout.fillWidth: true
            font.pixelSize: panel.theme.captionSize
            elide: Text.ElideMiddle
            text: panel.status.inbox ? "本机接收目录   " + panel.status.inbox : "关闭此窗口后，传输仍会继续。"
        }
    }
    TransferDropArea {
        objectName: "transferDrop"
        anchors.fill: parent
        theme: panel.theme
        enabled: panel.canSend && !panel.picking
        targetName: panel.target ? panel.target.name : ""
        submit: urls => panel.sendUrls(panel.destination, urls)
    }
}
