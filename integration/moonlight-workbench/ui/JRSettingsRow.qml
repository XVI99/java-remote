import QtQuick
import QtQuick.Layouts

RowLayout {
    id: row
    required property WorkbenchTheme theme
    property string title: ""
    property string description: ""

    Layout.fillWidth: true
    Layout.minimumHeight: theme.rowHeight
    spacing: theme.space12

    ColumnLayout {
        visible: row.title.length > 0 || row.description.length > 0
        Layout.fillWidth: true
        Layout.topMargin: row.theme.space4
        Layout.bottomMargin: row.theme.space4
        spacing: row.theme.space4
        Text {
            Layout.fillWidth: true
            text: row.title
            visible: text.length > 0
            textFormat: Text.PlainText
            font.pixelSize: row.theme.bodySize
            color: row.enabled ? row.theme.label : row.theme.disabled
            wrapMode: Text.Wrap
        }
        Text {
            Layout.fillWidth: true
            text: row.description
            visible: text.length > 0
            textFormat: Text.PlainText
            font.pixelSize: row.theme.captionSize
            color: row.enabled ? row.theme.secondaryLabel : row.theme.disabled
            wrapMode: Text.Wrap
        }
    }
}
