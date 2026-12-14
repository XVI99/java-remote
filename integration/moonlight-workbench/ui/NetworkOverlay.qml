import QtQuick
import QtQuick.Layouts
import JavaRemoteLocal 1.0

Rectangle {
    id: panel
    objectName: "remoteNetworkOverlay"
    required property WorkbenchTheme theme
    required property RemoteSession session
    required property RemoteVideoItem video
    required property real availableWidth
    required property int encoderKbps
    required property int transparency
    required property bool automatic
    readonly property var stats: visible ? session.metrics : ({})
    readonly property bool cropped: video.sourceCrop.width !== video.frameSize.width ||
                                    video.sourceCrop.height !== video.frameSize.height

    // Keep the panel out of the layout and leave the entire desktop interactive.
    width: Math.min(Math.ceil(336 * theme.textScale), Math.max(0, availableWidth - 24))
    height: values.implicitHeight + 16
    radius: theme.panelRadius
    enabled: false
    // The HUD has its own explicit opacity, including in solid/high contrast themes.
    readonly property real backgroundOpacity: 1 - Math.max(0, Math.min(100, transparency)) / 100
    color: Qt.alpha(theme.overlayBase, backgroundOpacity)
    border.color: Qt.alpha(theme.overlayLabel, (theme.highContrast ? 1 : theme.overlayBorder.a) * backgroundOpacity)

    component Metric: Text {
        property bool prominent: false
        color: prominent || panel.theme.highContrast ? panel.theme.overlayLabel : panel.theme.overlaySecondary
        font.pixelSize: prominent ? panel.theme.bodySize : panel.theme.captionSize
        font.weight: prominent ? Font.DemiBold : Font.Normal
        textFormat: Text.PlainText
        style: panel.backgroundOpacity < 0.55 ? Text.Outline : Text.Normal
        styleColor: panel.theme.overlayShadow
        Layout.fillWidth: true
        Layout.preferredWidth: 1
        minimumPixelSize: panel.theme.captionSize
        fontSizeMode: Text.HorizontalFit
        elide: Text.ElideRight
    }
    GridLayout {
        id: values
        anchors.centerIn: parent
        width: Math.max(0, parent.width - 24)
        columns: 3
        columnSpacing: 6
        rowSpacing: 3
        Metric { prominent: true; text: "延迟 " + (panel.stats.latency >= 0 ? panel.stats.latency + " ms" : "—") }
        Metric {
            objectName: "networkDeliveredFps"
            prominent: true
            Layout.preferredWidth: 1.15
            text: panel.visible ? "取帧 " + panel.session.frames.receivedFps.toFixed(1) + " FPS" : ""
        }
        Metric {
            prominent: true
            Layout.preferredWidth: 1.26
            text: "目标 " + (panel.encoderKbps > 0 ? (panel.encoderKbps / 1000).toFixed(1) + " Mbps" : "—")
        }
        Metric { text: "波动 " + (panel.stats.jitter >= 0 ? panel.stats.jitter + " ms" : "—") }
        Metric { text: "丢帧 " + (panel.stats.loss >= 0 ? panel.stats.loss + "%" : "—") }
        Metric { text: "FEC 失败 " + panel.stats.lost + " 帧" }
        Metric { text: panel.video.sourceCrop.width + " × " + panel.video.sourceCrop.height }
        Metric { text: panel.stats.packets + " 包" }
        Metric {
            text: panel.stats.adaptive ? "自动 " + Math.round(panel.stats.ratePermille / 10) + "%"
                  : panel.automatic ? "未启用自适应" : "固定码率"
        }
        Metric {
            Layout.columnSpan: 2
            text: panel.cropped ? "串流 " + panel.video.frameSize.width + " × " + panel.video.frameSize.height
                                 : panel.stats.congested ? "网络波动" : panel.stats.adaptive && panel.stats.ratePermille < 1000
                                   ? "按网络状况调整码率" : "单屏串流"
        }
        Metric { text: "FEC 修复 " + panel.stats.recovered + " 包" }
    }
}
