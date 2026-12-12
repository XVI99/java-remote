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

    // Window, navigation, grouped controls and floating surfaces.
    readonly property color background: dark ? "#1c1c1e" : "#f6f6f8"
    readonly property color sidebar: dark ? "#252527" : "#ebebef"
    readonly property color toolbar: dark ? "#222224" : "#f9f9fb"
    readonly property color surface: dark ? "#2c2c2e" : "#ffffff"
    readonly property color raisedSurface: dark ? "#3a3a3c" : "#ffffff"
    readonly property color popover: dark ? "#303032" : "#fafafa"
    readonly property color floatingSurface: Qt.alpha(popover, solidMaterials ? 1 : 0.94)
    readonly property int controlCenterWidth: Math.min(380, Math.ceil(356 * textScale))
    readonly property color field: dark ? "#222225" : "#ffffff"
    readonly property color separator: highContrast ? label : (dark ? "#21ffffff" : "#1c000000")
    readonly property color outline: highContrast ? label : (dark ? "#32ffffff" : "#2a000000")
    readonly property color shadow: dark ? "#66000000" : "#30000000"
    readonly property color scrim: dark ? "#66000000" : "#30000000"
    readonly property color label: dark ? "#f5f5f7" : "#1d1d1f"
    readonly property color secondaryLabel: highContrast ? label : (dark ? "#c6c6cc" : "#595961")
    readonly property color tertiaryLabel: highContrast ? label : (dark ? "#b5b5be" : "#676770")
    readonly property color disabled: dark ? "#939398" : "#76767c"
    readonly property color accent: dark ? "#0a84ff" : "#0072e5"
    readonly property color accentLabel: highContrast ? focus : (dark ? "#8bc6ff" : "#005bb8")
    readonly property color focus: dark ? "#9dcfff" : "#0053ad"
    readonly property color success: dark ? "#30d158" : "#177a41"
    readonly property color warning: dark ? "#ffbf5a" : "#945000"
    readonly property color danger: dark ? "#ffaaa3" : "#b4231b"
    readonly property color selection: dark ? "#233f61" : "#deedff"
    readonly property color selectionHover: dark ? "#294e75" : "#cde4ff"
    readonly property color hoverSurface: dark ? "#424245" : "#e9e9ed"
    readonly property color pressedSurface: dark ? "#4c4c4f" : "#dcdce1"
    readonly property color segmentTrack: dark ? "#18181b" : "#e3e3e8"
    readonly property color segmentFill: dark ? "#49494d" : "#ffffff"
    readonly property color track: dark ? "#636368" : "#c9c9ce"
    readonly property color thumb: "#ffffff"
    // Filled buttons use a deeper accent to keep small white text legible.
    readonly property color onPrimary: "#ffffff"
    readonly property color primaryFill: highContrast ? "#004f9f" : "#0667cb"
    readonly property color primaryHover: highContrast ? "#0059af" : "#0870d5"
    readonly property color primaryPressed: "#044e9f"
    readonly property color dangerFill: highContrast ? "#94190f" : "#bf2b21"
    readonly property color dangerHover: highContrast ? "#a51d10" : "#d12d23"
    readonly property color dangerPressed: "#981d14"

    // Streaming HUD colors stay readable on both dark and bright desktops.
    readonly property color overlayBase: "#111923"
    readonly property color overlayLabel: "#ffffff"
    readonly property color overlaySecondary: "#e0ffffff"
    readonly property color overlayBorder: "#55ffffff"
    readonly property color overlayShadow: "#99000000"

    function fontSize(pixels: real): int { return Math.round(pixels * textScale) }
    readonly property int captionSize: fontSize(12)
    readonly property int bodySize: fontSize(13)
    readonly property int subheadSize: fontSize(15)
    readonly property int titleSize: fontSize(17)
    readonly property int headingSize: fontSize(22)

    readonly property int space4: 4
    readonly property int space8: 8
    readonly property int space12: 12
    readonly property int space16: 16
    readonly property int space20: 20
    readonly property int space24: 24
    readonly property int space32: 32
    readonly property int space40: 40
    readonly property int space48: 48
    readonly property int gap: space8
    readonly property int rowInset: space12
    readonly property int margin: space16
    readonly property int panelInset: space20
    readonly property int fieldRadius: 6
    readonly property int controlRadius: 7
    readonly property int rowRadius: 8
    readonly property int panelRadius: 12
    readonly property int popoverRadius: 16
    readonly property int smallIconSize: 16
    readonly property int iconSize: 18
    readonly property int deviceIconSize: 32
    readonly property int sidebarWidth: Math.min(260, Math.max(220, Math.ceil(236 * textScale)))
    readonly property int rowHeight: Math.ceil(44 * textScale)
    readonly property int controlHeight: Math.ceil(32 * textScale)
    readonly property int primaryHeight: Math.ceil(36 * textScale)
    readonly property int toolbarHeight: Math.max(44, primaryHeight + space8)

    readonly property int microMotion: staticMotion ? 0 : 120
    readonly property int slideMotion: staticMotion ? 0 : 160
    readonly property int popupMotion: staticMotion ? 0 : 160
}
