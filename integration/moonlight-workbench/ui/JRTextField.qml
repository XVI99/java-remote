import QtQuick
import QtQuick.Controls.Basic

TextField {
    id: control
    required property WorkbenchTheme theme

    implicitHeight: theme.controlHeight
    leftPadding: theme.space12
    rightPadding: theme.space12
    topPadding: 0
    bottomPadding: 0
    color: enabled ? theme.label : theme.disabled
    placeholderTextColor: theme.tertiaryLabel
    selectionColor: theme.primaryFill
    selectedTextColor: theme.onPrimary
    font.pixelSize: theme.bodySize
    selectByMouse: true
    hoverEnabled: true

    background: Rectangle {
        implicitWidth: 200
        radius: control.theme.fieldRadius
        color: control.enabled ? control.theme.field : control.theme.surface
        border.color: control.hovered || control.activeFocus ? control.theme.focus : control.theme.outline
        Behavior on border.color { ColorAnimation { duration: control.theme.microMotion } }
        JRFocusRing {
            theme: control.theme
            visible: control.activeFocus
            cornerRadius: control.theme.fieldRadius
        }
    }
}
