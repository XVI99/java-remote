import QtQuick
import QtQuick.Controls.impl

IconImage {
    required property WorkbenchTheme theme
    property int size: theme.iconSize

    width: size
    height: size
    sourceSize: Qt.size(size, size)
    color: enabled ? theme.label : theme.disabled
    fillMode: Image.PreserveAspectFit
    Accessible.ignored: true
}
