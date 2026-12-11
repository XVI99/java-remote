import QtQuick
import QtQuick.Controls.Basic
import QtQuick.Layouts
import JavaRemoteLocal 1.0

ColumnLayout {
    id: pane
    required property WorkbenchTheme theme
    required property LocalAccess access
    property bool active: false
    spacing: 16
    component Label: Text {
        color: pane.theme.label
        font.pixelSize: pane.theme.fontSize(13)
        wrapMode: Text.Wrap
        textFormat: Text.PlainText
    }
    Label { text: "账号与设备"; font.pixelSize: pane.theme.fontSize(22); font.weight: Font.DemiBold }
    Label { Layout.fillWidth: true; text: "当前账号  " + (access.state.username || "未登录") }
    Label { Layout.fillWidth: true; text: "Tailscale · " + (access.state.network || "正在检测") }
    Label { Layout.fillWidth: true; text: access.state.online ? "本机在线 · 可由同一账号的设备连接" : (access.state.message || "等待上线") }
    Label { Layout.fillWidth: true; visible: !!access.state.address; text: "本机地址  " + (access.state.address || "") }
    Label {
        Layout.fillWidth: true
        color: pane.theme.secondaryLabel
        text: "其他电脑使用相同账号和密码登录后，会在 Tailscale 网络中验证身份并同步设备列表。重新打开应用会自动登录并上线。"
    }
    RowLayout {
        Layout.fillWidth: true; visible: !!access.state.running
        Label { Layout.fillWidth: true; text: access.state.privacy || "" }
        GlassButton {
            theme: pane.theme
            text: access.state.privacyAuthorized ? "关闭隐私屏" : "授权本次隐私屏"
            enabled: !access.busy
            onClicked: access.request({command:access.state.privacyAuthorized?"privacy-off":"privacy-on"})
        }
    }
    GlassButton { theme: pane.theme; text: "退出账号"; enabled: !access.busy; onClicked: logoutConfirm.open() }
    Popup {
        id: logoutConfirm
        parent: Overlay.overlay; anchors.centerIn: parent
        width: Math.min(360,parent.width-32); padding: 24
        modal: true; focus: true
        background: Rectangle { color: pane.theme.raisedSurface; radius: 18; border.color: pane.theme.separator }
        contentItem: ColumnLayout {
            spacing: 16
            Label { Layout.fillWidth: true; text: "退出会停止本机访问，并撤销本机已记住的连接授权。" }
            RowLayout {
                Layout.alignment: Qt.AlignRight
                GlassButton { theme: pane.theme; text: "取消"; primary: true; onClicked: logoutConfirm.close() }
                GlassButton { theme: pane.theme; text: "退出账号"; onClicked: if(access.request({command:"logout"}))logoutConfirm.close() }
            }
        }
    }
}
