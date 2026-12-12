import QtQuick
import QtQuick.Controls.Basic
import QtQuick.Layouts

ItemDelegate {
    id: item
    required property WorkbenchTheme theme
    required property string availability
    required property bool online
    property bool account: false
    property bool selected: false

    implicitHeight: Math.ceil((account ? 60 : 54) * theme.textScale)
    leftPadding: theme.space12
    rightPadding: theme.space12
    topPadding: 0
    bottomPadding: 0
    hoverEnabled: true
    highlighted: selected
    Accessible.name: text
    Accessible.description: availability
    Accessible.selected: selected
    Keys.onReturnPressed: click()
    Keys.onEnterPressed: click()

    background: Rectangle {
        radius: item.theme.rowRadius
        color: item.down ? item.theme.pressedSurface
             : item.highlighted ? (item.hovered ? item.theme.selectionHover : item.theme.selection)
             : item.hovered ? item.theme.hoverSurface : "transparent"
        border.width: item.highlighted && item.theme.highContrast ? 1 : 0
        border.color: item.theme.focus
        Behavior on color { ColorAnimation { duration: item.theme.microMotion } }
        JRFocusRing {
            theme: item.theme
            visible: item.visualFocus
            cornerRadius: item.theme.rowRadius
        }
    }
    contentItem: RowLayout {
        spacing: item.theme.space12
        JRIcon {
            theme: item.theme
            source: item.account ? "qrc:/jrc/icons/circle-user-round.svg"
                                 : "qrc:/jrc/icons/monitor.svg"
            color: item.selected || item.account ? item.theme.accentLabel : item.theme.secondaryLabel
            size: item.account ? item.theme.deviceIconSize : item.theme.iconSize + 4
        }
        ColumnLayout {
            Layout.fillWidth: true
            spacing: 2
            Text {
                id: label
                Layout.fillWidth: true
                text: item.text
                color: item.theme.label
                textFormat: Text.PlainText
                font.weight: item.selected || item.account ? Font.DemiBold : Font.Medium
                font.pixelSize: item.theme.bodySize
                elide: Text.ElideRight
            }
            RowLayout {
                Layout.fillWidth: true
                spacing: 6
                JRStatusIndicator { theme: item.theme; online: item.online }
                Text {
                    Layout.fillWidth: true
                    text: item.availability
                    color: item.theme.secondaryLabel
                    textFormat: Text.PlainText
                    font.pixelSize: item.theme.captionSize
                    elide: Text.ElideRight
                }
            }
        }
        JRIcon {
            visible: item.account
            theme: item.theme
            source: "qrc:/jrc/icons/chevron-right.svg"
            color: item.theme.secondaryLabel
            size: item.theme.smallIconSize
        }
    }
    JRTooltip {
        theme: item.theme
        visible: item.hovered && (label.truncated || item.account)
        text: item.account ? "账号与本机 · " + item.text : item.text
    }
}
