pragma ComponentBehavior: Bound

import QtQuick
import QtQuick.Controls.Basic
import QtQuick.Layouts
import JavaRemoteLocal 1.0

ColumnLayout {
    id: pane
    required property WorkbenchTheme theme
    required property LocalAccess access
    property bool active: false
    signal done()
    spacing: 0
    onActiveChanged: if (!active) { logoutConfirm.close(); revokeConfirm.close() }
    // Keep the delegates and keyboard focus when only network statistics change.
    readonly property string pairedSnapshot: active ? JSON.stringify(access.state.paired || []) : "[]"
    readonly property var pairedClients: JSON.parse(pairedSnapshot)

    component Note: Text {
        color: pane.theme.secondaryLabel
        font.pixelSize: pane.theme.bodySize
        wrapMode: Text.Wrap
        textFormat: Text.PlainText
    }
    component Rule: Rectangle {
        Layout.fillWidth: true
        implicitHeight: 1
        color: pane.theme.separator
    }

    RowLayout {
        Layout.fillWidth: true
        Layout.bottomMargin: pane.theme.space16
        spacing: pane.theme.space12
        JRIcon {
            theme: pane.theme
            source: "qrc:/jrc/icons/circle-user-round.svg"
            color: pane.theme.accentLabel
            size: pane.theme.deviceIconSize
        }
        ColumnLayout {
            Layout.fillWidth: true
            spacing: pane.theme.space4
            Note {
                Layout.fillWidth: true
                text: pane.access.state.username || "账号与设备"
                color: pane.theme.label
                font.pixelSize: pane.theme.titleSize
                font.weight: Font.DemiBold
                Accessible.role: Accessible.Heading
            }
            RowLayout {
                spacing: pane.theme.space8
                JRStatusIndicator { theme: pane.theme; online: !!pane.access.state.online }
                Note {
                    Layout.fillWidth: true
                    text: pane.access.state.online ? "本机可被连接" : pane.access.state.outgoing ? "可连接其他设备，本机暂不可被控"
                          : pane.access.state.helperUnavailable ? "本机服务暂不可用"
                          : pane.access.state.starting ? "正在检查网络" : "等待 Tailscale 连接"
                }
            }
        }
    }

    JRButton {
        objectName: "retryLocalService"
        theme: pane.theme
        text: "重试本机服务"
        visible: !!pane.access.state.helperUnavailable
        enabled: !pane.access.busy
        Layout.bottomMargin: pane.theme.space12
        onClicked: pane.access.retryNow()
    }
    Rule {}
    JRSettingsRow {
        theme: pane.theme
        title: "Tailscale"
        Note {
            Layout.maximumWidth: pane.width * 0.7
            text: pane.access.state.network || "正在检测"
        }
    }
    Rule {}
    JRSettingsRow {
        theme: pane.theme
        title: "本机访问地址"
        visible: !!pane.access.state.address
        TextEdit {
            text: (pane.access.state.address || "") + (pane.access.state.port ? ":" + pane.access.state.port : "")
            readOnly: true
            selectByMouse: true
            textFormat: TextEdit.PlainText
            font.pixelSize: pane.theme.bodySize
            color: pane.theme.secondaryLabel
            selectionColor: pane.theme.primaryFill
            selectedTextColor: pane.theme.onPrimary
            Accessible.name: "本机访问地址"
        }
    }
    Rule { visible: !!pane.access.state.address }
    JRSettingsRow {
        theme: pane.theme
        visible: !!pane.access.state.privacy && !!pane.access.state.online
        title: "本机隐私屏"
        description: pane.access.state.privacy || ""
    }
    Note {
        Layout.fillWidth: true
        Layout.topMargin: pane.theme.space16
        visible: !pane.access.state.online && !pane.access.state.starting
        color: pane.theme.warning
        text: pane.access.state.message || "正在等待本机上线。"
    }
    Note {
        Layout.fillWidth: true
        Layout.topMargin: pane.theme.space16
        text: "同一账号的设备会在 Tailscale 网络内同步。如果连接失败，请检查两端应用版本和防火墙设置。"
    }
    JRSettingsRow {
        theme: pane.theme
        Layout.topMargin: pane.theme.space12
        visible: !!pane.access.state.running && !!pane.access.state.privacyAuthorized
        title: "对方可控制本机隐私屏"
        description: "紧急解除后，本次会话将无法再次开启。"
        JRButton {
            theme: pane.theme
            text: "紧急解除"
            enabled: !pane.access.busy
            onClicked: pane.access.request({ command: "privacy-off" })
        }
    }

    Rule {
        visible: pane.pairedClients.length > 0
        Layout.topMargin: pane.theme.space12
    }
    Note {
        Layout.fillWidth: true
        Layout.topMargin: pane.theme.space12
        visible: pane.pairedClients.length > 0
        text: "已获本机授权的设备"
    }
    Repeater {
        model: pane.pairedClients
        delegate: JRSettingsRow {
            id: pairedRow
            required property var modelData
            theme: pane.theme
            title: modelData.name
            description: "配对标识  " + String(modelData.id).slice(0, 8)
            JRButton {
                theme: pane.theme
                text: "撤销配对"
                flat: true
                danger: true
                enabled: !pane.access.busy && !!pane.access.state.online
                Accessible.name: "撤销与" + pairedRow.title + "的配对"
                onClicked: {
                    revokeConfirm.client = pairedRow.modelData
                    revokeConfirm.open()
                }
            }
        }
    }
    JRDialog {
        id: revokeConfirm
        property var client: ({})
        theme: pane.theme
        title: "撤销配对？"
        onOpened: keepPairing.forceActiveFocus(Qt.PopupFocusReason)
        contentItem: ColumnLayout {
            spacing: pane.theme.space16
            Note {
                Layout.fillWidth: true
                text: "撤销“" + (revokeConfirm.client.name || "") + "”在本机的配对凭据。对方仍可使用相同账号和密码重新配对。"
            }
            RowLayout {
                Layout.alignment: Qt.AlignRight
                spacing: pane.theme.space8
                JRButton {
                    id: keepPairing
                    theme: pane.theme
                    text: "取消"
                    onClicked: revokeConfirm.close()
                }
                JRButton {
                    theme: pane.theme
                    text: "撤销配对"
                    danger: true
                    enabled: !pane.access.busy && pane.pairedClients.some(p => p.id === revokeConfirm.client.id)
                    onClicked: if (pane.access.request({command:"revoke",id:revokeConfirm.client.id})) revokeConfirm.close()
                }
            }
        }
    }
    RowLayout {
        Layout.fillWidth: true
        Layout.topMargin: pane.theme.space24
        JRButton {
            theme: pane.theme
            text: "退出账号"
            flat: true
            danger: true
            icon.source: "qrc:/jrc/icons/log-out.svg"
            enabled: !pane.access.busy
            onClicked: logoutConfirm.open()
        }
        Item { Layout.fillWidth: true }
        JRButton {
            theme: pane.theme
            text: "完成"
            Layout.minimumWidth: pane.theme.fontSize(72)
            primary: true
            onClicked: pane.done()
        }
    }

    JRDialog {
        id: logoutConfirm
        theme: pane.theme
        title: "退出账号？"
        onOpened: staySignedIn.forceActiveFocus(Qt.PopupFocusReason)
        contentItem: ColumnLayout {
            spacing: pane.theme.space16
            Note {
                Layout.fillWidth: true
                text: "退出会停止本机访问，并撤销本机已记住的连接授权。"
            }
            RowLayout {
                Layout.alignment: Qt.AlignRight
                spacing: pane.theme.space8
                JRButton {
                    id: staySignedIn
                    theme: pane.theme
                    text: "取消"
                    onClicked: logoutConfirm.close()
                }
                JRButton {
                    theme: pane.theme
                    text: "退出账号"
                    danger: true
                    enabled: !pane.access.busy
                    onClicked: if (pane.access.request({command:"logout"})) logoutConfirm.close()
                }
            }
        }
    }
}
