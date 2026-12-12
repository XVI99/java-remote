import QtQuick

Rectangle {
    id: status
    required property WorkbenchTheme theme
    property bool online: false
    property int size: theme.space8

    implicitWidth: size
    implicitHeight: size
    radius: width / 2
    color: online ? theme.success : theme.disabled
    border.width: theme.highContrast ? 1 : 0
    border.color: theme.label
    Accessible.role: Accessible.StaticText
    Accessible.name: online ? qsTr("在线") : qsTr("离线")
    Behavior on color { ColorAnimation { duration: status.theme.microMotion } }
}
