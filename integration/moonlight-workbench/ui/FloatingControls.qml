import QtQuick
import QtQuick.Controls.Basic
import QtQuick.Layouts

Rectangle {
    id: handle
    objectName: "remoteFloatingButton"
    required property WorkbenchTheme theme
    signal controlCenterRequested()
    signal exitRequested()

    // Store a fraction along an edge so a monitor or DPI change cannot strand the handle.
    property int edge: Qt.RightEdge
    property real fraction: 0.22
    readonly property real inset: 6
    readonly property real travelX: Math.max(1, parent.width - width - 2 * inset)
    readonly property real travelY: Math.max(1, parent.height - height - 2 * inset)
    width: theme.primaryHeight
    height: width
    x: touch.dragging ? touch.pos.x : inset + Math.round(travelX *
        (edge === Qt.LeftEdge ? 0 : edge === Qt.RightEdge ? 1 : fraction))
    y: touch.dragging ? touch.pos.y : inset + Math.round(travelY *
        (edge === Qt.TopEdge ? 0 : edge === Qt.BottomEdge ? 1 : fraction))
    radius: width / 2
    color: Qt.alpha(theme.overlayBase, theme.solidMaterials ? 1 : 0.84)
    border.color: activeFocus || theme.highContrast ? theme.overlayLabel : theme.overlayBorder
    opacity: theme.solidMaterials || touch.containsMouse || touch.pressed || actions.visible ? 1 : 0.66
    Behavior on opacity { NumberAnimation { duration: handle.theme.microMotion } }
    onVisibleChanged: if (!visible) actions.close()
    Accessible.role: Accessible.Button
    Accessible.name: "控制中心和退出全屏"
    Accessible.onPressAction: actions.open()

    activeFocusOnTab: true
    Keys.onReturnPressed: actions.open()
    Keys.onSpacePressed: actions.open()
    JRIcon {
        anchors.centerIn: parent
        theme: handle.theme
        source: "qrc:/jrc/icons/sliders-horizontal.svg"
        color: theme.overlayLabel
    }
    JRTooltip {
        theme: handle.theme
        text: "控制中心和退出全屏 · 拖动吸附到边缘"
        visible: touch.containsMouse && !touch.pressed && !actions.visible
    }
    MouseArea {
        id: touch
        anchors.fill: parent
        hoverEnabled: true
        preventStealing: true
        property point grab
        property point pos
        property bool dragging: false
        cursorShape: dragging ? Qt.ClosedHandCursor : Qt.PointingHandCursor
        onPressed: mouse => { grab = Qt.point(mouse.x, mouse.y) }
        onPositionChanged: mouse => {
            if (!pressed) return
            const dx = mouse.x - grab.x, dy = mouse.y - grab.y
            if (!dragging && Math.hypot(dx, dy) < Application.styleHints.startDragDistance) return
            pos = Qt.point(Math.max(handle.inset, Math.min(handle.inset + handle.travelX, handle.x + dx)),
                           Math.max(handle.inset, Math.min(handle.inset + handle.travelY, handle.y + dy)))
            dragging = true
        }
        onCanceled: dragging = false
        onReleased: mouse => {
            if (!dragging) {
                if (containsMouse) actions.open()
                return
            }
            const left = pos.x - handle.inset, top = pos.y - handle.inset
            const right = handle.travelX - left, bottom = handle.travelY - top
            if (Math.min(left, right) < Math.min(top, bottom)) {
                handle.edge = left < right ? Qt.LeftEdge : Qt.RightEdge
                handle.fraction = top / handle.travelY
            } else {
                handle.edge = top < bottom ? Qt.TopEdge : Qt.BottomEdge
                handle.fraction = left / handle.travelX
            }
            dragging = false
        }
    }

    JRPopover {
        id: actions
        theme: handle.theme
        objectName: "remoteFloatingMenu"
        parent: Overlay.overlay
        x: !parent ? 0 : handle.x < parent.width / 2 ? handle.x + handle.width + 6 : handle.x - width - 6
        y: !parent ? 0 : Math.max(6, Math.min(parent.height - height - 6, handle.y + (handle.height - height) / 2))
        padding: 5
        modal: true
        dim: false
        focus: true
        closePolicy: Popup.CloseOnEscape | Popup.CloseOnPressOutside
        contentItem: ColumnLayout {
            spacing: 2
            JRButton {
                objectName: "remoteFloatingControlCenter"
                theme: handle.theme
                flat: true
                icon.source: "qrc:/jrc/icons/sliders-horizontal.svg"
                text: "控制中心"
                onClicked: { actions.close(); handle.controlCenterRequested() }
            }
            JRButton {
                objectName: "remoteExitFullscreen"
                theme: handle.theme
                flat: true
                icon.source: "qrc:/jrc/icons/minimize.svg"
                text: "退出全屏"
                onClicked: { actions.close(); handle.exitRequested() }
            }
        }
    }
}
