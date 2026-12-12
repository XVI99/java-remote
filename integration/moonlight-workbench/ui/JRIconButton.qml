import QtQuick
import QtQuick.Controls.Basic

JRButton {
    id: control

    flat: true
    display: AbstractButton.IconOnly
    implicitWidth: implicitHeight
    horizontalPadding: 0

    JRTooltip {
        theme: control.theme
        text: control.text
        visible: control.enabled && control.visible && !control.down && text.length > 0
                 && (control.hovered || control.visualFocus)
    }
}
