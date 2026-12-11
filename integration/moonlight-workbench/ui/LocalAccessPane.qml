import QtQuick
import QtQuick.Controls.Basic
import QtQuick.Layouts
import JavaRemoteLocal 1.0

ColumnLayout {
    id: pane
    required property WorkbenchTheme theme
    property bool active: false
    spacing: 12
    LocalAccess { id: access }
    onActiveChanged: if (active) access.initialize()
    Timer {
        interval: 2000
        repeat: true
        running: pane.active || !!access.state.running
        onTriggered: access.request({command: "status"})
    }
    component Label: Text {
        color: pane.theme.label
        font.pixelSize: pane.theme.fontSize(13)
        wrapMode: Text.Wrap
        textFormat: Text.PlainText
    }
    component Field: TextField {
        Layout.fillWidth: true
        font.pixelSize: pane.theme.fontSize(13)
        color: pane.theme.label
        selectByMouse: true
        placeholderTextColor: pane.theme.secondaryLabel
        enabled: !access.busy && !access.state.running
        background: Rectangle {
            implicitHeight: pane.theme.controlHeight
            color: pane.theme.surface
            radius: pane.theme.fieldRadius
            border.width: 1
            border.color: parent.activeFocus ? pane.theme.focus : pane.theme.separator
        }
    }
    Label {
        text: "允许本机被连接"
        font.family: "Georgia"
        font.pixelSize: pane.theme.fontSize(22)
    }
    Label {
        Layout.fillWidth: true
        text: "在另一台设备上填写本机地址，连接后在这里确认配对。"
        color: pane.theme.secondaryLabel
    }
    Label { Layout.fillWidth: true; text: "Tailscale · " + (access.state.network || "正在检测") }
    RowLayout {
        Layout.fillWidth: true
        Field {
            id: bindAddress
            objectName: "localAccessAddress"
            placeholderText: "填写本机的 Tailscale IP"
            Accessible.name: "本机 Tailscale IP"
            maximumLength: 15
        }
        GlassButton {
            theme: pane.theme
            text: "使用检测地址"
            enabled: !access.busy && !access.state.running && !!access.state.suggestedAddress
            onClicked: bindAddress.text = access.state.suggestedAddress
        }
    }
    Field {
        id: port
        objectName: "localAccessPort"
        text: "47989"
        placeholderText: "连接端口"
        Accessible.name: "本机连接端口"
        maximumLength: 5
        validator: IntValidator { bottom: 1029; top: 65514 }
    }
    Label {
        Layout.fillWidth: true
        visible: !!access.state.running
        text: access.state.running ? "本机连接地址  " + access.state.address + ":" + access.state.port : ""
    }
    Label {
        Layout.fillWidth: true
        text: access.state.message || ""
        visible: text !== ""
        color: pane.theme.secondaryLabel
    }
    GlassButton {
        theme: pane.theme
        primary: !access.state.running
        text: access.busy ? "正在处理…" : access.state.running ? "关闭本机访问" : "允许连接"
        enabled: !access.busy && (access.state.running || (bindAddress.text.trim() !== "" && port.acceptableInput))
        onClicked: access.request(access.state.running ? {command: "stop"} :
                                 {command: "start",address: bindAddress.text.trim(),port: port.text})
    }
    Repeater {
        model: access.state.pending || []
        delegate: RowLayout {
            required property var modelData
            Layout.fillWidth: true
            Label { text: modelData.name || "待配对设备"; Layout.fillWidth: true }
            TextField {
                id: pin
                placeholderText: "四位配对码"
                color: pane.theme.label
                maximumLength: 4
                echoMode: TextInput.Password
                Layout.preferredWidth: 110
                validator: RegularExpressionValidator { regularExpression: /[0-9]{4}/ }
            }
            GlassButton {
                theme: pane.theme
                text: "确认"
                enabled: !access.busy && pin.acceptableInput
                onClicked: {
                    access.request({command: "approve",id: modelData.id,pin: pin.text})
                    pin.clear()
                }
            }
        }
    }
    Repeater {
        model: access.state.paired || []
        delegate: RowLayout {
            required property var modelData
            Layout.fillWidth: true
            Label { text: modelData.name || "已配对设备"; Layout.fillWidth: true }
            GlassButton {
                theme: pane.theme
                text: "撤销配对"
                enabled: !access.busy
                onClicked: access.request({command: "revoke",id: modelData.id})
            }
        }
    }
    RowLayout {
        visible: !!access.state.running
        Layout.fillWidth: true
        Label { Layout.fillWidth: true; text: access.state.privacy || "" }
        GlassButton {
            theme: pane.theme
            text: access.state.privacyAuthorized ? "撤销防窥" : "授权本次防窥"
            enabled: !access.busy
            onClicked: access.request({command: access.state.privacyAuthorized ? "privacy-off" : "privacy-on"})
        }
    }
}
