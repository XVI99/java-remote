pragma ComponentBehavior: Bound

import QtQuick

DropArea {
    id: dropArea
    required property WorkbenchTheme theme
    required property string targetName
    required property var submit
    // A move reported back to Explorer could delete the source after a drag.
    onEntered: drag => {
        drag.accepted = drag.hasUrls && !!(drag.supportedActions & Qt.CopyAction)
            && drag.urls.every(url => url.toString().toLowerCase().startsWith("file:"))
    }
    onDropped: drop => {
        if (dropArea.enabled && drop.hasUrls && (drop.supportedActions & Qt.CopyAction) && dropArea.submit(drop.urls))
            drop.accept(Qt.CopyAction)
        else drop.accepted = false
    }
    Rectangle {
        anchors.fill: parent
        anchors.margins: dropArea.theme.space8
        radius: dropArea.theme.panelRadius
        visible: dropArea.containsDrag
        color: Qt.alpha(dropArea.theme.overlayBase, 0.88)
        border.color: dropArea.theme.accent
        border.width: 2
        Text {
            anchors.centerIn: parent
            width: parent.width - dropArea.theme.space32
            text: "松开发送到 " + dropArea.targetName
            textFormat: Text.PlainText
            horizontalAlignment: Text.AlignHCenter
            elide: Text.ElideMiddle
            color: dropArea.theme.overlayLabel
            font.pixelSize: dropArea.theme.headingSize
            font.weight: Font.DemiBold
        }
    }
}
