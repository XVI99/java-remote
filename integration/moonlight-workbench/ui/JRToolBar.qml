import QtQuick
import QtQuick.Controls.Basic

ToolBar {
    id: bar
    required property WorkbenchTheme theme

    implicitHeight: theme.toolbarHeight
    padding: theme.space12
    leftPadding: padding
    rightPadding: padding
    topPadding: 0
    bottomPadding: 0
    spacing: theme.gap
    font.pixelSize: theme.bodySize
    background: Rectangle {
        color: bar.theme.toolbar
        Rectangle {
            width: parent.width
            height: 1
            anchors.bottom: parent.bottom
            color: bar.theme.separator
        }
    }
}
