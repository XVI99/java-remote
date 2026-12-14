pragma ComponentBehavior: Bound

import QtQuick
import QtQuick.Controls.Basic
import QtQuick.Layouts

Rectangle {
    id: sidebar
    required property WorkbenchTheme theme
    required property var devices
    required property var account
    required property string selectedId
    required property bool checking
    required property bool locked
    required property bool connected
    readonly property bool unavailable: account.online === false
    readonly property string query: searchField.visible ? searchField.text.trim().toLowerCase() : ""
    readonly property var results: query === "" ? devices
        : devices.filter(device => device.name.toLowerCase().includes(query) || device.address.includes(query))
    signal openAccount()
    signal addDevice()
    signal syncDevices()
    signal selectDevice(string deviceId)

    implicitWidth: theme.sidebarWidth
    color: theme.sidebar

    ColumnLayout {
        anchors.fill: parent
        anchors.margins: sidebar.theme.space12
        spacing: sidebar.theme.space8
        RowLayout {
            Layout.leftMargin: sidebar.theme.space12
            Layout.preferredHeight: sidebar.theme.toolbarHeight - sidebar.theme.space8
            spacing: sidebar.theme.space8
            Image {
                source: "qrc:/jrc/app-icon.png"
                Layout.preferredWidth: 28
                Layout.preferredHeight: 28
                sourceSize: Qt.size(56, 56)
                fillMode: Image.PreserveAspectFit
                Accessible.ignored: true
            }
            Text {
                text: "giantsRemote"
                color: sidebar.theme.label
                font.pixelSize: sidebar.theme.titleSize
                font.weight: Font.DemiBold
                Accessible.role: Accessible.Heading
            }
        }
        JRDeviceItem {
            objectName: "workbenchOpenHost"
            theme: sidebar.theme
            Layout.fillWidth: true
            account: true
            online: !!sidebar.account.online
            text: sidebar.account.username || "账号与设备"
            availability: online ? "本机在线" : sidebar.account.outgoing ? "可连接其他设备"
                          : sidebar.account.starting ? "正在检测网络" : "等待网络"
            Accessible.name: "账号与本机，" + text
            onClicked: sidebar.openAccount()
        }
        Rectangle {
            Layout.fillWidth: true
            Layout.leftMargin: sidebar.theme.space12
            Layout.rightMargin: sidebar.theme.space12
            implicitHeight: 1
            color: sidebar.theme.separator
        }
        RowLayout {
            Layout.fillWidth: true
            Layout.topMargin: sidebar.theme.space8
            Layout.leftMargin: sidebar.theme.space12
            Layout.rightMargin: sidebar.theme.space12
            Text {
                Layout.fillWidth: true
                text: sidebar.account.syncing ? "正在同步设备…" : "我的设备"
                color: sidebar.theme.secondaryLabel
                font.pixelSize: sidebar.theme.captionSize
                font.weight: Font.DemiBold
                Accessible.role: Accessible.Heading
            }
            Text {
                text: sidebar.devices.length
                color: sidebar.theme.secondaryLabel
                font.pixelSize: sidebar.theme.captionSize
                Accessible.name: sidebar.devices.length + " 台设备"
            }
            JRIconButton {
                theme: sidebar.theme
                objectName: "workbenchSyncDevices"
                text: "通过 Tailscale 同步设备"
                icon.source: "qrc:/jrc/icons/refresh-cw.svg"
                enabled: !sidebar.locked && !sidebar.account.syncing && !!sidebar.account.loggedIn
                onClicked: sidebar.syncDevices()
            }
        }
        JRTextField {
            id: searchField
            theme: sidebar.theme
            Layout.fillWidth: true
            visible: sidebar.devices.length > 5
            placeholderText: "搜索名称或地址"
            Accessible.name: placeholderText
            leftPadding: sidebar.theme.smallIconSize + sidebar.theme.space16
            onAccepted: if (!sidebar.locked && sidebar.results.length) {
                sidebar.selectDevice(sidebar.results[0].id)
                deviceList.forceActiveFocus(Qt.TabFocusReason)
            }
            Keys.onEscapePressed: event => {
                if (text) clear()
                else event.accepted = false
            }
            JRIcon {
                anchors.left: parent.left
                anchors.leftMargin: sidebar.theme.space8
                anchors.verticalCenter: parent.verticalCenter
                theme: sidebar.theme
                source: "qrc:/jrc/icons/search.svg"
                color: sidebar.theme.secondaryLabel
                size: sidebar.theme.smallIconSize
            }
        }
        ListView {
            id: deviceList
            Layout.fillWidth: true
            Layout.fillHeight: true
            model: sidebar.results
            spacing: 2
            clip: true
            boundsBehavior: Flickable.StopAtBounds
            activeFocusOnTab: count > 0 && !sidebar.locked
            keyNavigationEnabled: false
            highlightMoveDuration: sidebar.theme.microMotion
            currentIndex: sidebar.results.findIndex(device => device.id === sidebar.selectedId)
            Accessible.name: "我的设备"
            ScrollBar.vertical: ScrollBar {}
            function moveTo(index) {
                if (sidebar.locked || count < 1) return
                const next = Math.max(0, Math.min(index, count - 1))
                sidebar.selectDevice(sidebar.results[next].id)
                positionViewAtIndex(next, ListView.Contain)
            }
            Keys.onDownPressed: moveTo(currentIndex + 1)
            Keys.onUpPressed: moveTo(currentIndex - 1)
            Keys.onPressed: event => {
                if (event.key === Qt.Key_Home || event.key === Qt.Key_End) {
                    moveTo(event.key === Qt.Key_Home ? 0 : count - 1)
                    event.accepted = true
                }
            }
            delegate: JRDeviceItem {
                id: device
                required property var modelData
                width: deviceList.width
                theme: sidebar.theme
                text: modelData.name
                selected: modelData.id === sidebar.selectedId
                online: (selected && sidebar.connected) || (!!modelData.online && sidebar.account.outgoing !== false)
                availability: selected && sidebar.connected ? "已连接"
                             : sidebar.account.outgoing === false ? "等待网络"
                             : online && modelData.tabletFiles === true ? "在线 · 可传文件"
                             : online && modelData.host === false ? "在线 · 暂不可控"
                             : online ? "在线" : sidebar.checking ? "正在验证" : "离线"
                focusPolicy: Qt.NoFocus
                enabled: !sidebar.locked || selected
                onClicked: {
                    sidebar.selectDevice(modelData.id)
                    deviceList.forceActiveFocus(Qt.MouseFocusReason)
                }
            }
            Text {
                visible: !deviceList.count
                anchors.top: parent.top
                anchors.left: parent.left
                anchors.margins: sidebar.theme.space12
                text: sidebar.query ? "没有匹配的设备" : "暂无其他设备"
                font.pixelSize: sidebar.theme.bodySize
                color: sidebar.theme.secondaryLabel
            }
        }
        JRButton {
            Layout.fillWidth: true
            theme: sidebar.theme
            icon.source: "qrc:/jrc/icons/plus.svg"
            text: "添加设备"
            onClicked: sidebar.addDevice()
        }
    }
    Rectangle {
        anchors.right: parent.right
        height: parent.height
        width: 1
        color: sidebar.theme.separator
    }
}
