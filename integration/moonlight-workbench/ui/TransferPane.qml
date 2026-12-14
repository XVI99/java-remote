pragma ComponentBehavior: Bound

import QtQuick
import QtQuick.Controls.Basic
import QtQuick.Layouts

// A pane owns its navigation and selection. Directory pages arrive separately
// from progress updates, and may outlive the selected device or this window.
JRGlassPanel {
    id: pane
    required property var access
    required property string side
    required property string scope
    required property string unavailable
    required property bool tablet
    property string peerId: ""
    property string address: ""
    readonly property bool remote: side === "remote"
    readonly property string rootPath: remote && tablet ? "/" : ""
    readonly property bool atRoot: path === rootPath
    readonly property bool drive: /^[A-Za-z]:[\\/]$/.test(path)
    readonly property bool editing: pathField.activeFocus
    readonly property bool dirty: pathField.text !== path
    readonly property bool blocked: (restoring && busy) || dirty || drive || (path !== "" && message !== "")
    readonly property bool available: scope !== ""
    readonly property bool interactive: available && !busy && !dirty && !message
    readonly property int limit: remote && tablet ? 1 : 32
    readonly property string prefix: "transfer" + (remote ? "Remote" : "Local")
    objectName: prefix + "Pane"

    property string path: ""
    property string parentPath: ""
    property var entries: []
    property var selected: []
    property int offset: 0
    property var history: []
    property bool more: false
    property string message: ""
    property int generation: 0
    property string serial: ""
    property bool authenticating: false
    property bool retried: false
    property bool refreshed: false
    property bool restoring: false
    property bool inboxOnly: false
    property bool recoveryPending: false
    property bool recoverable: false
    readonly property bool busy: serial !== ""
    property string queryPath: ""
    property int queryOffset: 0
    property var queryHistory: []
    property bool mounted: false
    signal warning(string reason)
    signal pairRequired(string token)

    Component.onCompleted: {
        mounted = true
        reset()
    }
    onScopeChanged: if (mounted) reset()

    function reset() {
        recoveryPending = recoverable = false
        deadline.stop()
        serial = ""
        authenticating = retried = false
        inboxOnly = false
        restoring = !!scope && !(remote && tablet)
        path = parentPath = queryPath = pathField.text = scope ? rootPath : ""
        message = ""
        offset = queryOffset = 0
        history = []
        entries = []
        selected = []
        more = false
        // Wait for address, id and any tablet capabilities to settle together.
        const revision = ++generation
        if (scope) Qt.callLater(() => { if (revision === pane.generation) pane.load(pane.rootPath, 0, [], pane.restoring) })
    }
    function loadRoot() {
        if (available) load(rootPath)
    }
    function load(folder, start = 0, pages = [], restore = false) {
        if (!available) return
        if (folder.length > 4096) {
            fail("路径过长，请重新输入。")
            return
        }
        inboxOnly = false
        restoring = restore
        refreshed = false
        queryPath = folder
        queryOffset = start
        queryHistory = pages
        if (folder !== path) selected = []
        authenticating = retried = false
        message = ""
        pathField.text = folder
        pathField.cursorPosition = folder.length
        submit()
    }
    // Only retry a read of the current directory. A proof update can arrive
    // before its stale error, so keep a single edge until that reply settles.
    function readinessChanged() {
        if (!available || !remote || tablet || authenticating || retried || (!busy && !recoverable)) return
        recoveryPending = true
        Qt.callLater(pane.recoverRead)
    }
    function recoverRead() {
        if (!recoveryPending || !recoverable || busy || !available || authenticating || retried) return
        recoveryPending = false
        if (pathField.text !== queryPath || path !== queryPath) return
        message = ""
        if (inboxOnly) { inboxOnly = false; restoring = true }
        submit()
    }
    function submit() {
        recoveryPending = recoverable = false
        serial = side + "-" + (++generation)
        deadline.interval = 20000
        deadline.restart()
        if (!access.browseFiles(side, restoring ? "@resume" : queryPath, queryOffset, remote ? address : "", remote ? peerId : "", serial))
            fail("暂时无法读取目录，请稍后刷新。", true)
    }
    function fail(reason, transient = false) {
        recoverable = transient && remote && !tablet && !retried && !authenticating
        if (recoverable && recoveryPending) Qt.callLater(pane.recoverRead)
        deadline.stop()
        authenticating = false
        serial = ""
        message = reason
    }
    function authorized(token, error) {
        if (!available || !authenticating || token !== serial) return
        authenticating = false
        if (error) fail(error)
        else submit()
    }
    function receive(page) {
        if (!available || !busy || authenticating || page.side !== side || page.serial !== serial) return
        // Only a typed response from the authenticated helper can request first
        // pairing. Permission errors and expired permissions must not trigger it.
        if (remote && !tablet && !retried && page.pairRequired === true) {
            retried = authenticating = true
            deadline.interval = 50000
            deadline.restart()
            pairRequired(serial)
            return
        }
        // Only a read can refresh the existing desktop session. No send or pull is replayed.
        if (remote && !tablet && page.retryRead === true && !refreshed) {
            refreshed = true
            submit()
            return
        }
        // A signed legacy peer accepts normal deliveries but cannot list drives.
        // Only convert the initial implicit location. Never redirect a chosen path.
        if (page.inboxOnly === true && restoring && remote && !tablet && !path && !dirty) {
            inboxOnly = true
            restoring = false
            fail("在左侧选择文件或文件夹，即可发送到对方收件目录。", true)
            return
        }
        if (page.error) {
            fail(page.error, true)
            return
        }
        // Qt exposes a QVariantList as a sequence, not a JavaScript Array.
        if (page.offset !== queryOffset || typeof page.path !== "string" || !page.entries ||
                typeof page.entries.length !== "number" || page.entries.length > 100 ||
                (page.more && !page.entries.length)) {
            fail("目录数据不完整，请刷新重试。")
            return
        }
        recoveryPending = recoverable = false
        deadline.stop()
        if (page.path !== path) selected = []
        restoring = false
        queryPath = path = page.path
        parentPath = page.parent || rootPath
        pathField.text = path
        pathField.cursorPosition = path.length
        offset = queryOffset
        history = queryHistory
        entries = page.entries
        more = !!page.more
        serial = ""
        listing.positionViewAtBeginning()
    }
    function refresh() {
        selected = []
        load(queryPath, queryOffset, queryHistory, restoring)
    }
    function choose(entry) {
        if (!interactive || (entry.directory && (tablet || atRoot))) return
        const key = entry.path
        if (selected.includes(key)) selected = selected.filter(path => path !== key)
        else if (limit === 1) selected = [key]
        else if (selected.length >= limit) warning("一次最多选择 " + limit + " 个项目。")
        else selected = selected.concat([key])
    }

    Timer {
        id: deadline
        interval: 20000
        onTriggered: pane.fail("读取目录超时，请检查设备连接后刷新。", true)
    }
    component Tool: JRIconButton {
        theme: pane.theme
        implicitWidth: implicitHeight
    }
    component LabelText: Text {
        font.pixelSize: pane.theme.captionSize
        color: pane.theme.secondaryLabel
        elide: Text.ElideRight
        textFormat: Text.PlainText
    }
    ColumnLayout {
        anchors.fill: parent
        anchors.margins: pane.theme.space8
        spacing: pane.theme.space4
        RowLayout {
            Layout.fillWidth: true
            spacing: pane.theme.space4
            LabelText {
                Layout.leftMargin: pane.theme.space4
                Layout.fillWidth: true
                Layout.preferredWidth: 1
                font.pixelSize: pane.theme.subheadSize
                font.weight: Font.DemiBold
                color: pane.theme.label
                text: pane.remote ? (pane.tablet ? "远端 · iPad" : "远端") : "本机"
                Accessible.role: Accessible.Heading
            }
            Tool {
                objectName: pane.prefix + "Root"
                text: pane.rootPath ? "共享根目录" : "所有磁盘"
                icon.source: "qrc:/jrc/icons/hard-drive.svg"
                enabled: pane.available
                onClicked: pane.loadRoot()
            }
            Tool {
                objectName: pane.prefix + "Up"
                text: "上一级目录"
                icon.source: "qrc:/jrc/icons/chevron-up.svg"
                enabled: pane.available && !pane.busy && (!pane.atRoot || pane.dirty)
                onClicked: pane.load(pane.dirty ? pane.path : pane.parentPath)
            }
            Tool {
                objectName: pane.prefix + "Refresh"
                text: "刷新目录"
                icon.source: "qrc:/jrc/icons/refresh-cw.svg"
                loading: pane.busy
                enabled: pane.available
                onClicked: pane.refresh()
            }
        }
        RowLayout {
            Layout.fillWidth: true
            spacing: pane.theme.space4
            JRTextField {
                id: pathField
                objectName: pane.prefix + "Path"
                theme: pane.theme
                Layout.fillWidth: true
                Layout.preferredWidth: 1
                enabled: pane.available && !pane.busy
                Accessible.name: pane.remote ? "远端目录路径" : "本机目录路径"
                placeholderText: pane.inboxOnly ? "对方收件目录" : pane.rootPath ? "iPad 共享目录" : "所有磁盘，或输入完整路径"
                onAccepted: pane.load(text || pane.rootPath)
                Keys.onEscapePressed: {
                    text = pane.path
                    if (pane.message) pane.load(pane.path)
                }
                JRTooltip {
                    theme: pane.theme
                    visible: pathField.hovered && !pathField.activeFocus && pathField.contentWidth > pathField.availableWidth
                    text: pathField.text
                }
            }
            Tool {
                objectName: pane.prefix + "Go"
                text: "前往目录"
                icon.source: "qrc:/jrc/icons/arrow-right.svg"
                enabled: pane.available && !pane.busy
                onClicked: pane.load(pathField.text || pane.rootPath)
            }
        }
        Item {
            Layout.fillWidth: true
            Layout.fillHeight: true
            Layout.minimumHeight: pane.theme.controlHeight
            ListView {
                id: listing
                objectName: pane.prefix + "List"
                anchors.fill: parent
                clip: true
                enabled: pane.interactive
                visible: pane.available && !pane.busy && !pane.message
                opacity: pane.dirty ? 0.54 : 1
                boundsBehavior: Flickable.StopAtBounds
                keyNavigationEnabled: true
                activeFocusOnTab: true
                ScrollBar.vertical: ScrollBar {}
                model: pane.entries
                delegate: ItemDelegate {
                    id: entry
                    required property var modelData
                    required property int index
                    readonly property bool directory: !!modelData.directory
                    readonly property bool selectable: !directory || (!pane.tablet && !pane.atRoot)
                    readonly property bool chosen: pane.selected.includes(modelData.path)
                    objectName: pane.prefix + "Entry-" + index
                    width: listing.width - pane.theme.space8
                    height: pane.theme.controlHeight + pane.theme.space4
                    padding: pane.theme.space4
                    hoverEnabled: true
                    focusPolicy: Qt.ClickFocus
                    Accessible.name: modelData.name
                    Accessible.description: directory ? "双击或回车打开" : pane.sizeLabel(modelData.size)
                    Accessible.selected: chosen
                    onPressed: listing.currentIndex = index
                    onClicked: if (selectable) pane.choose(modelData)
                    onDoubleClicked: if (directory) pane.load(modelData.path)
                    Keys.onReturnPressed: directory ? pane.load(modelData.path) : pane.choose(modelData)
                    Keys.onEnterPressed: directory ? pane.load(modelData.path) : pane.choose(modelData)
                    background: Rectangle {
                        radius: pane.theme.rowRadius
                        color: entry.chosen ? pane.theme.selection
                            : entry.hovered ? pane.theme.hoverSurface : "transparent"
                        border.width: entry.visualFocus ? 1 : 0
                        border.color: pane.theme.focus
                    }
                    contentItem: RowLayout {
                        spacing: pane.theme.space8
                        Rectangle {
                            visible: entry.selectable
                            Layout.preferredWidth: pane.theme.smallIconSize
                            Layout.preferredHeight: pane.theme.smallIconSize
                            radius: pane.theme.space4
                            color: entry.chosen ? pane.theme.primaryFill : "transparent"
                            border.color: entry.chosen ? pane.theme.primaryFill : pane.theme.track
                            JRIcon {
                                anchors.centerIn: parent
                                visible: entry.chosen
                                theme: pane.theme
                                source: "qrc:/jrc/icons/check.svg"
                                size: pane.theme.smallIconSize
                                color: pane.theme.onPrimary
                            }
                        }
                        JRIcon {
                            theme: pane.theme
                            source: !entry.directory ? "qrc:/jrc/icons/file.svg"
                                : pane.atRoot && !pane.rootPath ? "qrc:/jrc/icons/hard-drive.svg"
                                : "qrc:/jrc/icons/folder.svg"
                            color: entry.directory ? pane.theme.accentLabel : pane.theme.secondaryLabel
                        }
                        LabelText {
                            Layout.fillWidth: true
                            Layout.preferredWidth: 1
                            text: entry.modelData.name
                            elide: Text.ElideMiddle
                            color: pane.theme.label
                            font.pixelSize: pane.theme.bodySize
                        }
                        LabelText {
                            visible: !entry.directory
                            text: entry.directory ? "" : pane.sizeLabel(entry.modelData.size)
                        }
                        Tool {
                            objectName: pane.prefix + "Open-" + entry.index
                            visible: entry.directory
                            text: "打开文件夹"
                            icon.source: "qrc:/jrc/icons/chevron-right.svg"
                            onClicked: pane.load(entry.modelData.path)
                        }
                    }
                    JRTooltip {
                        theme: pane.theme
                        visible: entry.hovered
                        text: entry.modelData.path
                    }
                }
            }
            LabelText {
                objectName: pane.prefix + "Message"
                anchors.centerIn: parent
                width: parent.width - pane.theme.space16
                horizontalAlignment: Text.AlignHCenter
                wrapMode: Text.Wrap
                maximumLineCount: Math.max(1, Math.floor(parent.height / (font.pixelSize * 1.5)))
                text: !pane.available ? pane.unavailable : pane.message ? pane.message
                    : pane.authenticating ? "正在打开远端目录…"
                    : pane.busy ? "正在读取目录…" : !pane.entries.length ? "此目录为空" : ""
                color: pane.message && !pane.inboxOnly ? pane.theme.danger : pane.theme.secondaryLabel
            }
        }
        RowLayout {
            Layout.fillWidth: true
            spacing: pane.theme.space4
            LabelText {
                Layout.fillWidth: true
                Layout.preferredWidth: 1
                Layout.leftMargin: pane.theme.space4
                text: !pane.available ? "" : pane.busy ? "正在加载" : pane.inboxOnly ? "对方收件目录" : pane.message ? "请重新选择目录"
                      : pane.dirty ? "按回车前往目录" : pane.selected.length ? "已选 " + pane.selected.length + " 项"
                      : pane.atRoot && !pane.rootPath ? "双击打开磁盘" : "单击选择，双击进入"
            }
            Tool {
                visible: pane.selected.length > 0
                objectName: pane.prefix + "Clear"
                text: "清空选择"
                icon.source: "qrc:/jrc/icons/x.svg"
                onClicked: pane.selected = []
            }
            LabelText {
                visible: pane.entries.length > 0 && pane.interactive
                text: (pane.offset + 1) + "–" + (pane.offset + pane.entries.length)
            }
            Tool {
                objectName: pane.prefix + "Previous"
                text: "上一页"
                icon.source: "qrc:/jrc/icons/chevron-right.svg"
                rotation: 180
                enabled: pane.interactive && pane.history.length > 0
                onClicked: pane.load(pane.path, pane.history[pane.history.length - 1], pane.history.slice(0, -1))
            }
            Tool {
                objectName: pane.prefix + "Next"
                text: "下一页"
                icon.source: "qrc:/jrc/icons/chevron-right.svg"
                enabled: pane.interactive && pane.more
                onClicked: pane.load(pane.path, pane.offset + pane.entries.length, pane.history.concat([pane.offset]))
            }
        }
    }
    required property var sizeLabel
}
