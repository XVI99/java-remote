import QtQuick
import QtQuick.Controls.Basic

Popup {
    id: popover
    required property WorkbenchTheme theme

    popupType: Popup.Item
    padding: theme.space12
    margins: theme.space8
    focus: true
    closePolicy: Popup.CloseOnEscape | Popup.CloseOnPressOutside
    font.pixelSize: theme.bodySize
    background: JRGlassPanel {
        theme: popover.theme
        floating: true
    }

    onAboutToShow: if (!theme.staticMotion) fade.restart()
    NumberAnimation {
        id: fade
        target: popover
        property: "opacity"
        from: 0.55
        to: 1
        duration: popover.theme.popupMotion
        easing.type: Easing.OutCubic
    }
}
