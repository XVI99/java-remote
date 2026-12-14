pragma ComponentBehavior: Bound

import QtQuick
import QtQuick.Controls.Basic
import QtQuick.Controls.impl

Button {
    id: control
    required property WorkbenchTheme theme
    property bool primary: false
    property color labelColor: theme.label
    property bool danger: false
    property bool loading: false
    readonly property bool filled: primary || (danger && !flat)
    readonly property color foreground: {
        if (!enabled && !loading) return theme.disabled
        if (filled) return theme.onPrimary
        if (danger) return theme.danger
        return checked || highlighted ? theme.accentLabel : labelColor
    }

    implicitHeight: primary ? theme.primaryHeight : theme.controlHeight
    implicitWidth: Math.max(44, implicitContentWidth + leftPadding + rightPadding)
    horizontalPadding: primary ? theme.space16 : theme.space12
    verticalPadding: 0
    spacing: theme.space8
    icon.width: theme.iconSize
    icon.height: theme.iconSize
    icon.color: foreground
    font.pixelSize: theme.bodySize
    font.weight: filled ? Font.DemiBold : Font.Medium
    hoverEnabled: true
    focusPolicy: Qt.StrongFocus
    Accessible.name: text
    Accessible.description: loading ? qsTr("正在处理") : ""
    Keys.onReturnPressed: click()
    Keys.onEnterPressed: click()

    // Preserve the caller's enabled binding while blocking repeated submissions.
    states: State {
        when: control.loading
        PropertyChanges { control.enabled: false }
    }

    contentItem: IconLabel {
        visible: !control.loading
        spacing: control.spacing
        mirrored: control.mirrored
        display: control.display
        icon: control.icon
        text: control.text
        font: control.font
        color: control.foreground
    }

    Loader {
        anchors.centerIn: parent
        active: control.loading
        sourceComponent: JRIcon {
            theme: control.theme
            source: "qrc:/jrc/icons/loader-circle.svg"
            color: control.foreground
            RotationAnimator on rotation {
                running: !control.theme.staticMotion && control.visible
                from: 0
                to: 360
                duration: 900
                loops: Animation.Infinite
            }
        }
    }

    background: Rectangle {
        radius: control.theme.controlRadius
        color: {
            if (!control.enabled && !control.loading)
                return control.flat ? "transparent" : control.theme.surface
            if (control.filled) {
                if (control.danger)
                    return control.down ? control.theme.dangerPressed :
                           control.hovered ? control.theme.dangerHover : control.theme.dangerFill
                return control.down ? control.theme.primaryPressed :
                       control.hovered ? control.theme.primaryHover : control.theme.primaryFill
            }
            if (control.down) return control.theme.pressedSurface
            if (control.checked || control.highlighted)
                return control.hovered ? control.theme.selectionHover : control.theme.selection
            if (control.hovered) return control.theme.hoverSurface
            return control.flat ? "transparent" : control.theme.raisedSurface
        }
        border.width: control.visualFocus || control.theme.highContrast || (!control.filled && !control.flat) ? 1 : 0
        border.color: control.visualFocus || control.checked ? control.theme.focus : control.theme.outline
        Behavior on color { ColorAnimation { duration: control.theme.microMotion } }
        JRFocusRing { theme: control.theme; visible: control.visualFocus }
    }
}
