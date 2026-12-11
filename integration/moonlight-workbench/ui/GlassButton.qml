import QtQuick
import QtQuick.Controls.Basic

Button {
    id: control
    required property WorkbenchTheme theme
    property bool primary: false

    implicitHeight: theme.controlHeight
    implicitWidth: Math.max(44, label.implicitWidth + leftPadding + rightPadding)
    leftPadding: 12
    rightPadding: 12
    topPadding: 0
    bottomPadding: 0
    hoverEnabled: true

    contentItem: Text {
        id: label
        text: control.text
        color: !control.enabled ? control.theme.disabled : control.primary ? "white" : control.theme.label
        font.pixelSize: control.theme.fontSize(13)
        font.weight: Font.Medium
        horizontalAlignment: Text.AlignHCenter
        verticalAlignment: Text.AlignVCenter
    }

    background: Rectangle {
        radius: control.theme.fieldRadius
        color: {
            if (!control.enabled) return control.theme.surface
            if (control.primary) {
                if (control.down) return control.theme.primaryPressed
                return control.hovered ? control.theme.primaryHover : control.theme.primaryFill
            }
            if (control.down) return control.theme.pressedSurface
            if (control.hovered) return control.theme.hoverSurface
            return control.flat ? "transparent" : control.theme.raisedSurface
        }
        border.width: control.visualFocus || !control.flat || control.theme.highContrast ? 1 : 0
        border.color: control.visualFocus ? (control.primary ? "white" : control.theme.focus)
                                          : control.primary && !control.theme.highContrast ? "transparent"
                                                                                          : control.theme.separator
        Behavior on color { ColorAnimation { duration: control.theme.microMotion } }
    }
}
