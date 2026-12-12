import QtQuick
import QtQuick.Controls.Basic

ToolTip {
    id: tip
    required property WorkbenchTheme theme

    popupType: Popup.Item
    delay: 480
    timeout: 4500
    margins: theme.space8
    horizontalPadding: theme.space8
    verticalPadding: theme.space4
    font.pixelSize: theme.captionSize
    contentItem: Text {
        text: tip.text
        textFormat: Text.PlainText
        font: tip.font
        color: tip.theme.label
        wrapMode: Text.Wrap
    }
    background: Rectangle {
        radius: tip.theme.fieldRadius
        color: tip.theme.popover
        border.color: tip.theme.outline
    }
}
