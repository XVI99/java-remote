pragma ComponentBehavior: Bound

import QtQuick
import QtQuick.Controls.Basic

ComboBox {
    id: control
    required property WorkbenchTheme theme
    readonly property int optionHeight: theme.primaryHeight

    implicitWidth: Math.ceil(152 * theme.textScale)
    implicitHeight: theme.controlHeight
    padding: theme.space8
    spacing: theme.space8
    hoverEnabled: true
    focusPolicy: Qt.StrongFocus
    font.pixelSize: theme.bodySize

    contentItem: Text {
        text: control.displayText
        textFormat: Text.PlainText
        color: control.enabled ? control.theme.label : control.theme.disabled
        font: control.font
        verticalAlignment: Text.AlignVCenter
        elide: Text.ElideRight
    }

    indicator: JRIcon {
        theme: control.theme
        size: theme.smallIconSize
        x: control.mirrored ? control.padding : control.width - width - control.padding
        y: (control.height - height) / 2
        color: control.enabled ? theme.secondaryLabel : theme.disabled
        source: "qrc:/jrc/icons/chevron-down.svg"
    }

    background: Rectangle {
        radius: control.theme.controlRadius
        color: !control.enabled ? control.theme.surface
             : control.down ? control.theme.pressedSurface
             : control.hovered ? control.theme.hoverSurface : control.theme.raisedSurface
        border.color: control.theme.outline
        Behavior on color { ColorAnimation { duration: control.theme.microMotion } }
        JRFocusRing { theme: control.theme; visible: control.visualFocus }
    }

    delegate: ItemDelegate {
        id: option
        required property int index
        required property var model
        readonly property bool selected: index === control.currentIndex
        readonly property int checkInset: control.theme.smallIconSize + control.theme.space12

        width: ListView.view.width
        implicitHeight: control.optionHeight
        leftPadding: control.mirrored ? checkInset : control.theme.space8
        rightPadding: control.mirrored ? control.theme.space8 : checkInset
        verticalPadding: 0
        hoverEnabled: control.hoverEnabled
        highlighted: index === control.highlightedIndex
        text: model[control.textRole]
        Accessible.selected: selected

        contentItem: Text {
            text: option.text
            textFormat: Text.PlainText
            color: control.theme.label
            font.pixelSize: control.theme.bodySize
            font.weight: option.selected ? Font.DemiBold : Font.Normal
            verticalAlignment: Text.AlignVCenter
            elide: Text.ElideRight
        }

        indicator: JRIcon {
            theme: control.theme
            visible: option.selected
            size: theme.smallIconSize
            x: control.mirrored ? theme.space8 : option.width - width - theme.space8
            y: (option.height - height) / 2
            source: "qrc:/jrc/icons/check.svg"
            color: theme.accentLabel
        }

        background: Rectangle {
            radius: control.theme.fieldRadius
            color: option.down ? control.theme.pressedSurface
                 : option.selected ? (option.highlighted ? control.theme.selectionHover : control.theme.selection)
                 : option.highlighted ? control.theme.hoverSurface : "transparent"
            border.width: control.theme.highContrast && (option.highlighted || option.selected) ? 1 : 0
            border.color: option.highlighted ? control.theme.focus : control.theme.separator
            Behavior on color { ColorAnimation { duration: control.theme.microMotion } }
        }
    }

    // Leave keyboard focus on the ComboBox so Escape cancels just this menu.
    popup: Popup {
        popupType: Popup.Item
        y: control.height + control.theme.space4
        width: control.width
        implicitHeight: control.count * control.optionHeight + topPadding + bottomPadding
        height: Overlay.overlay ? Math.min(implicitHeight, Math.max(0, Overlay.overlay.height - topMargin - bottomMargin))
                                : implicitHeight
        padding: control.theme.space4
        margins: control.theme.space8

        contentItem: ListView {
            clip: true
            implicitHeight: contentHeight
            model: control.delegateModel
            currentIndex: control.highlightedIndex
            highlightMoveDuration: 0
            boundsBehavior: Flickable.StopAtBounds
            ScrollIndicator.vertical: ScrollIndicator {}
        }

        background: JRGlassPanel {
            theme: control.theme
            floating: true
            radius: theme.panelRadius
        }
    }
}
