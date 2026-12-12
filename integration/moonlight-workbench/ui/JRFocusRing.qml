import QtQuick

Rectangle {
    required property WorkbenchTheme theme
    property real cornerRadius: theme.controlRadius

    anchors.fill: parent
    anchors.margins: -3
    color: "transparent"
    border.color: theme.focus
    border.width: theme.highContrast ? 3 : 2
    radius: cornerRadius + 3
    z: 1
}
