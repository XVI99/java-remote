pragma ComponentBehavior: Bound

import QtQuick
import QtQuick.Controls.Basic
import QtQuick.Shapes

ComboBox {
    id: control
    required property WorkbenchTheme theme
    readonly property int optionHeight: Math.ceil(36 * theme.textScale)

    implicitWidth: Math.ceil(152 * theme.textScale)
    implicitHeight: theme.controlHeight
    padding: 10
    spacing: 6
    hoverEnabled: true

    contentItem: Text {
        text: control.displayText
        color: control.enabled ? control.theme.label : control.theme.disabled
        font.pixelSize: control.theme.fontSize(13)
        verticalAlignment: Text.AlignVCenter
        elide: Text.ElideRight
    }

    indicator: Shape {
        width: 12
        height: 12
        x: control.mirrored ? control.padding : control.width - width - control.padding
        y: (control.height - height) / 2
        ShapePath {
            strokeColor: control.enabled ? control.theme.secondaryLabel : control.theme.disabled
            strokeWidth: 1.3
            capStyle: ShapePath.RoundCap
            joinStyle: ShapePath.RoundJoin
            fillColor: "transparent"
            startX: 2; startY: 4
            PathLine { x: 6; y: 8 }
            PathLine { x: 10; y: 4 }
        }
    }

    background: Rectangle {
        radius: control.theme.fieldRadius
        color: !control.enabled ? control.theme.surface
             : control.down ? control.theme.pressedSurface
             : control.hovered ? control.theme.hoverSurface : control.theme.raisedSurface
        border.width: 1
        border.color: control.visualFocus ? control.theme.focus : control.theme.separator
        Behavior on color { ColorAnimation { duration: control.theme.microMotion } }
    }

    delegate: ItemDelegate {
        id: option
        required property int index
        required property var model
        readonly property bool selected: index === control.currentIndex

        width: ListView.view.width
        implicitHeight: control.optionHeight
        leftPadding: control.mirrored ? 28 : 10
        rightPadding: control.mirrored ? 10 : 28
        topPadding: 0
        bottomPadding: 0
        hoverEnabled: control.hoverEnabled
        highlighted: index === control.highlightedIndex
        text: model[control.textRole]
        Accessible.selected: selected

        contentItem: Text {
            text: option.text
            color: control.theme.label
            font.pixelSize: control.theme.fontSize(13)
            font.weight: option.selected ? Font.DemiBold : Font.Normal
            verticalAlignment: Text.AlignVCenter
            elide: Text.ElideRight
        }

        indicator: Shape {
            visible: option.selected
            width: 14
            height: 14
            x: control.mirrored ? 8 : option.width - width - 8
            y: (option.height - height) / 2
            ShapePath {
                strokeColor: control.theme.focus
                strokeWidth: 1.6
                capStyle: ShapePath.RoundCap
                joinStyle: ShapePath.RoundJoin
                fillColor: "transparent"
                startX: 2.5; startY: 7
                PathLine { x: 5.5; y: 10 }
                PathLine { x: 11.5; y: 4 }
            }
        }

        background: Rectangle {
            radius: control.theme.fieldRadius
            color: option.selected ? (option.highlighted ? control.theme.selectionHover : control.theme.selection)
                 : option.down ? control.theme.pressedSurface
                 : option.highlighted ? control.theme.hoverSurface : "transparent"
            border.width: control.theme.highContrast && (option.highlighted || option.selected) ? 1 : 0
            border.color: option.highlighted ? control.theme.focus : control.theme.separator
            Behavior on color { ColorAnimation { duration: control.theme.microMotion } }
        }
    }

    popup: Popup {
        popupType: Popup.Item
        y: control.height + 4
        width: control.width
        height: control.count * control.optionHeight + topPadding + bottomPadding
        padding: 4
        margins: 8

        contentItem: ListView {
            clip: true
            implicitHeight: contentHeight
            model: control.delegateModel
            currentIndex: control.highlightedIndex
            highlightMoveDuration: 0
            boundsBehavior: Flickable.StopAtBounds
        }

        background: Rectangle {
            color: control.theme.raisedSurface
            radius: control.theme.fieldRadius + 2
            border.width: 1
            border.color: control.theme.separator
        }
    }
}
