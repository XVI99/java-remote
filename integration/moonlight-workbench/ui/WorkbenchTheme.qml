import QtQuick

QtObject {
    property real textScale: 1.0
    property bool followSystem: false
    property bool reduceTransparency: false
    property bool reduceMotion: false
    property bool increaseContrast: false

    readonly property bool dark: !followSystem || Application.styleHints.colorScheme === Qt.ColorScheme.Dark
    readonly property bool highContrast: increaseContrast ||
        Application.styleHints.accessibility.contrastPreference === Qt.ContrastPreference.HighContrast
    readonly property bool staticMotion: reduceMotion ||
        Application.styleHints.accessibility.motionPreference === Qt.MotionPreference.ReducedMotion
    readonly property bool solidMaterials: reduceTransparency || highContrast

    readonly property color background: dark ? "#1c1c1e" : "#ededf0"
    readonly property color surface: dark ? "#2c2c2e" : "#f6f6f8"
    readonly property color raisedSurface: dark ? "#3a3a3c" : "#ffffff"
    readonly property color label: dark ? "#f2f2f4" : "#1d1d1f"
    readonly property color secondaryLabel: highContrast ? label : (dark ? "#bdbdc3" : "#56565f")
    readonly property color disabled: dark ? "#a3a3a9" : "#6b6b74"
    readonly property color separator: highContrast ? label : (dark ? "#1affffff" : "#20000000")
    readonly property color accent: dark ? "#0a84ff" : "#0667cb"
    readonly property color focus: dark ? "#8ac5ff" : "#0059bc"
    readonly property color success: dark ? "#30d158" : "#186c45"
    readonly property color selection: dark ? "#243f60" : "#e2efff"
    readonly property color selectionHover: dark ? "#2b517e" : "#cce4ff"
    readonly property color hoverSurface: dark ? "#48484b" : "#ebebee"
    readonly property color pressedSurface: dark ? "#525255" : "#e0e0e5"
    readonly property color primaryFill: "#0667cb"
    readonly property color primaryHover: "#0870d5"
    readonly property color primaryPressed: "#055ab3"
    readonly property color track: dark ? "#69696e" : "#b6b6be"

    readonly property int gap: 8
    readonly property int rowInset: 12
    readonly property int margin: 16
    readonly property int panelInset: 20
    readonly property int fieldRadius: 6
    readonly property int panelRadius: 14
    readonly property int rowHeight: Math.ceil(44 * textScale)
    readonly property int controlHeight: Math.ceil(32 * textScale)
    readonly property int microMotion: staticMotion ? 0 : 200

    function fontSize(points) {
        return Math.round(points * textScale)
    }
}
