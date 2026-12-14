pragma ComponentBehavior: Bound

import QtQuick
import QtQuick.Controls.Basic
import QtQuick.Layouts

Control {
    id: control
    required property WorkbenchTheme theme
    required property list<string> model
    property list<string> objectNames: []
    property int currentIndex: 0

    // The owner can reject an activation while a remote operation is pending.
    signal activated(int index)

    implicitWidth: implicitContentWidth + leftPadding + rightPadding
    implicitHeight: theme.controlHeight
    padding: 3
    font.pixelSize: theme.bodySize
    Accessible.role: Accessible.Grouping

    function moveTo(index: int) {
        const next = choices.itemAt(index)
        if (next && next.enabled) {
            next.forceActiveFocus(Qt.TabFocusReason)
            activated(index)
        }
    }

    background: Rectangle {
        color: control.theme.segmentTrack
        border.color: control.theme.separator
        border.width: control.theme.highContrast ? 1 : 0
        radius: control.theme.rowRadius
    }

    contentItem: RowLayout {
        spacing: 0
        uniformCellSizes: true
        Repeater {
            id: choices
            model: control.model
            delegate: Button {
                id: segment
                required property int index
                required property string modelData

                objectName: index < control.objectNames.length ? control.objectNames[index] : ""
                Layout.fillHeight: true
                Layout.fillWidth: true
                Layout.minimumWidth: 0
                verticalPadding: 0
                horizontalPadding: control.theme.space12
                text: modelData
                font.pixelSize: control.font.pixelSize
                checked: control.currentIndex === index
                hoverEnabled: true
                focusPolicy: Qt.StrongFocus
                activeFocusOnTab: checked || (control.currentIndex < 0 && index === 0)
                Accessible.role: Accessible.RadioButton
                Accessible.name: text
                Accessible.checked: checked
                Accessible.checkable: true
                onClicked: control.activated(index)
                Keys.onLeftPressed: control.moveTo(index + (mirrored ? 1 : -1))
                Keys.onRightPressed: control.moveTo(index + (mirrored ? -1 : 1))
                Keys.onPressed: event => {
                    if (event.key === Qt.Key_Home || event.key === Qt.Key_End) {
                        control.moveTo(event.key === Qt.Key_Home ? 0 : choices.count - 1)
                        event.accepted = true
                    }
                }
                Keys.onReturnPressed: click()
                Keys.onEnterPressed: click()

                contentItem: Text {
                    text: segment.text
                    textFormat: Text.PlainText
                    horizontalAlignment: Text.AlignHCenter
                    verticalAlignment: Text.AlignVCenter
                    elide: Text.ElideRight
                    font.pixelSize: segment.font.pixelSize
                    font.weight: segment.checked ? Font.DemiBold : Font.Normal
                    color: !control || !control.theme ? "transparent"
                           : !segment.enabled ? control.theme.disabled
                           : segment.checked || segment.hovered ? control.theme.label : control.theme.secondaryLabel
                }
                background: Rectangle {
                    radius: control.theme.fieldRadius
                    color: segment.down ? control.theme.pressedSurface
                           : segment.checked ? control.theme.segmentFill
                           : segment.hovered ? control.theme.hoverSurface : "transparent"
                    border.width: segment.checked ? 1 : 0
                    border.color: control.theme.separator
                    Behavior on color { ColorAnimation { duration: control.theme.microMotion } }
                    JRFocusRing {
                        theme: control.theme
                        cornerRadius: control.theme.fieldRadius
                        visible: segment.visualFocus
                    }
                }
            }
        }
    }
}
