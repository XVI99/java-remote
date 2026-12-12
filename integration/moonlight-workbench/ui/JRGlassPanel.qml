pragma ComponentBehavior: Bound

import QtQuick
import QtQuick.Effects

Rectangle {
    id: panel
    required property WorkbenchTheme theme
    property bool floating: false
    property Item backdrop: null
    property point sampleOrigin: Qt.point(0, 0)
    readonly property bool frosted: backdrop !== null && !theme.solidMaterials &&
                                     GraphicsInfo.api !== GraphicsInfo.Software

    radius: floating ? theme.popoverRadius : theme.panelRadius
    color: floating ? (frosted ? theme.popover : theme.floatingSurface) : theme.surface
    border.color: floating ? theme.outline : theme.separator

    // Only floating surfaces need a shadow. The backdrop shader includes its own.
    Loader {
        z: -1
        anchors.fill: parent
        active: panel.visible && panel.floating && !panel.frosted &&
                !panel.theme.highContrast && GraphicsInfo.api !== GraphicsInfo.Software
        sourceComponent: RectangularShadow {
            radius: panel.radius
            color: panel.theme.shadow
            offset: Qt.vector2d(0, 4)
            blur: 18
        }
    }
    Loader {
        anchors.fill: parent
        active: panel.visible && panel.frosted
        sourceComponent: GlassPane {
            backdrop: panel.backdrop
            sampleOrigin: panel.sampleOrigin
            tint: panel.color
            edgeColor: panel.border.color
            radius: panel.radius
        }
    }
}
