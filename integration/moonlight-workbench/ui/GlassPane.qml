import QtQuick

Item {
    id: pane
    property Item backdrop
    property point sampleOrigin
    property bool solid: false
    property real radius: 12
    property color tint: "#3a3a3c"
    property color edgeColor: "#1affffff"
    readonly property int inset: 34
    // Never sample a hidden or zero-sized panel. Software rendering uses the solid fallback.
    readonly property bool glassAvailable: visible && width > 0 && height > 0 && !solid &&
        backdrop !== null && GraphicsInfo.api !== GraphicsInfo.Software

    ShaderEffectSource {
        id: sample
        visible: false
        sourceItem: pane.glassAvailable ? pane.backdrop : null
        sourceRect: Qt.rect(pane.sampleOrigin.x - pane.inset, pane.sampleOrigin.y - pane.inset,
                            pane.width + 2 * pane.inset, pane.height + 2 * pane.inset)
        textureSize: Qt.size(Math.max(1, Math.ceil(sourceRect.width / 4)),
                             Math.max(1, Math.ceil(sourceRect.height / 4)))
    }

    ShaderEffect {
        anchors.fill: parent
        anchors.margins: -shadowInset
        visible: pane.glassAvailable
        property var sampleTexture: sample
        property vector2d paneSize: Qt.vector2d(Math.max(1, pane.width), Math.max(1, pane.height))
        property real cornerRadius: pane.radius
        property real sampleInset: pane.inset
        property real shadowInset: 24
        property color tintColor: pane.tint
        fragmentShader: "qrc:/jrc/glass.frag.qsb"
    }

    Rectangle {
        anchors.fill: parent
        radius: pane.radius
        color: pane.glassAvailable ? "transparent" : pane.tint
        border.color: pane.edgeColor
        border.width: 1
        antialiasing: true
    }

}
