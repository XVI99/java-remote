import QtQuick
import QtQuick.Controls.Basic

Switch {
    id: control
    required property WorkbenchTheme theme

    implicitWidth: text ? implicitContentWidth : implicitIndicatorWidth
    implicitHeight: Math.max(theme.controlHeight, implicitContentHeight)
    padding: 0
    spacing: theme.space12
    font.pixelSize: theme.bodySize
    hoverEnabled: true
    focusPolicy: Qt.StrongFocus
    Keys.onReturnPressed: click()
    Keys.onEnterPressed: click()

    indicator: Rectangle {
        id: track
        implicitWidth: 38
        implicitHeight: 22
        x: control.mirrored ? control.leftPadding : control.width - width - control.rightPadding
        y: control.topPadding + (control.availableHeight - height) / 2
        radius: height / 2
        color: {
            if (!control.enabled) return control.checked ? control.theme.disabled : control.theme.track
            if (control.checked) return control.down ? control.theme.primaryPressed :
                                        control.hovered ? control.theme.primaryHover : control.theme.accent
            return control.down || control.hovered ? control.theme.disabled : control.theme.track
        }
        border.width: control.theme.highContrast ? 1 : 0
        border.color: control.theme.label
        Behavior on color { ColorAnimation { duration: control.theme.microMotion } }

        Rectangle {
            width: height + (control.down ? 2 : 0)
            height: track.height - 4
            x: 2 + control.visualPosition * (track.width - width - 4)
            y: 2
            radius: height / 2
            color: control.enabled ? control.theme.thumb : control.theme.raisedSurface
            border.width: 1
            border.color: control.theme.highContrast ? control.theme.accentLabel : control.theme.separator
            Behavior on x {
                enabled: !control.down
                NumberAnimation { duration: control.theme.slideMotion; easing.type: Easing.OutCubic }
            }
        }
        JRFocusRing {
            theme: control.theme
            cornerRadius: track.radius
            visible: control.visualFocus
        }
    }

    contentItem: Text {
        text: control.text
        textFormat: Text.PlainText
        font: control.font
        color: control.enabled ? control.theme.label : control.theme.disabled
        leftPadding: text && control.mirrored ? control.indicator.width + control.spacing : 0
        rightPadding: text && !control.mirrored ? control.indicator.width + control.spacing : 0
        verticalAlignment: Text.AlignVCenter
        elide: Text.ElideRight
    }
}
