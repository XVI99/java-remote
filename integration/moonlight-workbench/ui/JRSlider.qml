import QtQuick
import QtQuick.Controls.Basic

Slider {
    id: control
    required property WorkbenchTheme theme

    implicitWidth: horizontal ? 180 : theme.controlHeight
    implicitHeight: horizontal ? theme.controlHeight : 180
    padding: theme.space4
    hoverEnabled: true
    focusPolicy: Qt.StrongFocus

    background: Rectangle {
        id: track
        readonly property real thickness: control.theme.highContrast ? 6 : 4
        width: control.horizontal ? Math.max(0, control.availableWidth - control.implicitHandleWidth) : thickness
        height: control.horizontal ? thickness : Math.max(0, control.availableHeight - control.implicitHandleHeight)
        x: control.leftPadding + (control.availableWidth - width) / 2
        y: control.topPadding + (control.availableHeight - height) / 2
        color: control.theme.track
        radius: thickness / 2
        border.width: control.theme.highContrast ? 1 : 0
        border.color: control.theme.label

        Rectangle {
            width: control.horizontal ? track.width * control.position : track.width
            height: control.horizontal ? track.height : track.height * control.position
            x: control.horizontal && control.mirrored ? track.width - width : 0
            y: control.horizontal ? 0 : track.height - height
            radius: track.radius
            color: !control.enabled ? control.theme.disabled : control.theme.accent
        }
    }

    handle: Rectangle {
        implicitWidth: control.theme.iconSize
        implicitHeight: implicitWidth
        x: control.leftPadding + (control.availableWidth - width) * (control.horizontal ? control.visualPosition : 0.5)
        y: control.topPadding + (control.availableHeight - height) * (control.horizontal ? 0.5 : control.visualPosition)
        color: control.enabled ? control.theme.thumb : control.theme.track
        radius: width / 2
        border.width: control.theme.highContrast || control.pressed ? 2 : 1
        border.color: control.enabled && (control.hovered || control.pressed) ? control.theme.accent
                      : control.theme.highContrast ? control.theme.accentLabel : control.theme.outline
        scale: control.pressed ? 0.94 : control.hovered ? 1.07 : 1
        Behavior on scale { NumberAnimation { duration: control.theme.microMotion } }
        JRFocusRing {
            theme: control.theme
            cornerRadius: parent.radius
            visible: control.visualFocus
        }
    }
}
