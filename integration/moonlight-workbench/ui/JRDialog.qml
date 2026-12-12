pragma ComponentBehavior: Bound

import QtQuick
import QtQuick.Controls.Basic

Dialog {
    id: dialog
    required property WorkbenchTheme theme
    property Item backdrop: null

    parent: Overlay.overlay
    popupType: Popup.Item
    anchors.centerIn: parent
    width: parent ? Math.min(Math.round(420 * theme.textScale), parent.width - 2 * theme.margin) : 0
    padding: theme.panelInset
    margins: theme.margin
    modal: true
    focus: true
    closePolicy: Popup.CloseOnEscape | Popup.CloseOnPressOutside
    font.pixelSize: theme.bodySize
    Overlay.modal: Rectangle { color: dialog.theme.scrim }

    header: Text {
        visible: dialog.title.length > 0
        text: dialog.title
        textFormat: Text.PlainText
        color: dialog.theme.label
        font.pixelSize: dialog.theme.titleSize
        font.weight: Font.DemiBold
        topPadding: dialog.padding
        leftPadding: dialog.leftPadding
        rightPadding: dialog.rightPadding
        wrapMode: Text.Wrap
    }
    background: JRGlassPanel {
        theme: dialog.theme
        floating: true
        backdrop: dialog.backdrop
        sampleOrigin: backdrop && dialog.parent
            ? backdrop.mapFromItem(dialog.parent, dialog.x, dialog.y) : Qt.point(0, 0)
    }

    // Keep opened/closed and focus restoration synchronous with input.
    onAboutToShow: if (!theme.staticMotion) fade.restart()
    NumberAnimation {
        id: fade
        target: dialog
        property: "opacity"
        from: 0.55
        to: 1
        duration: dialog.theme.popupMotion
        easing.type: Easing.OutCubic
    }
}
