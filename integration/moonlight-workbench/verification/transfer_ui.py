"""Run python integration/moonlight-workbench/verification/transfer_ui.py with PySide6 >= 6.11.

Offscreen QML regression test. The mock bridge never reads the clipboard, files or network.
"""
import os
from pathlib import Path

os.environ["QT_QPA_PLATFORM"] = "offscreen"
os.environ["QT_QUICK_BACKEND"] = "software"

from PySide6.QtCore import QMimeData, QObject, QPoint, QPointF, Property, Qt, QUrl, Slot
from PySide6.QtGui import QDragEnterEvent, QDropEvent, QGuiApplication
from PySide6.QtQml import QQmlAbstractUrlInterceptor, QQmlComponent, QQmlEngine
from PySide6.QtQuick import QQuickWindow
from PySide6.QtTest import QTest

UI = Path(__file__).resolve().parents[1] / "ui"
ADDRESS = "100.64.0.10"


class Icons(QQmlAbstractUrlInterceptor):
    def intercept(self, url, kind):
        if url.toString().startswith("qrc:/jrc/icons/"):
            return QUrl.fromLocalFile(str(UI / "icons" / url.fileName()))
        return url


class Bridge(QObject):
    def __init__(self):
        super().__init__()
        self.calls = []

    @Property("QVariantMap", constant=True)
    def state(self):
        return {"online": True}

    @Property("QVariantMap", constant=True)
    def transferState(self):
        return {"jobs": [dict(id=phase, state=phase, name="example.txt", address=ADDRESS,
                              incoming=phase == "paused", total=1024, bytes=768, speed=12, eta=22)
                         for phase in ("running", "paused", "completed")]}

    @Slot(str, "QVariantList", str, result=bool)
    def sendFiles(self, address, urls, target):
        assert target == "fixture"
        self.calls.append(("send", address, urls))
        return True

    @Slot(str, str, result=bool)
    def pasteFiles(self, address, target):
        assert target == "fixture"
        self.calls.append(("paste", address))
        return True

    @Slot(str, str, result=bool)
    def transferAction(self, action, job_id):
        self.calls.append((action, job_id))
        return True


def drop(window, url, actions, expected):
    mime = QMimeData()
    mime.setUrls([QUrl(url)])
    pos = QPoint(100, 260)
    enter = QDragEnterEvent(pos, actions, mime, Qt.LeftButton, Qt.NoModifier)
    QGuiApplication.sendEvent(window, enter)
    assert enter.isAccepted() == expected
    event = QDropEvent(QPointF(pos), actions, mime, Qt.LeftButton, Qt.NoModifier)
    QGuiApplication.sendEvent(window, event)
    assert event.isAccepted() == expected
    if expected:
        assert event.dropAction() == Qt.CopyAction


def items(item):
    yield item
    for child in item.childItems():
        yield from items(child)


def main():
    app = QGuiApplication([])
    icons, bridge = Icons(), Bridge()
    engine = QQmlEngine()
    engine.addUrlInterceptor(icons)
    theme = QQmlComponent(engine, str(UI / "WorkbenchTheme.qml")).createWithInitialProperties(
        {"reduceMotion": True, "textScale": 1.25})
    component = QQmlComponent(engine, str(UI / "TransferWindow.qml"))
    window = component.createWithInitialProperties({
        "theme": theme, "access": bridge,
        "devices": [{"id": "fixture", "name": "Fixture", "address": ADDRESS, "online": True}]
    })
    assert isinstance(window, QQuickWindow), component.errorString()
    window.setProperty("targetId", "fixture")
    window.show()
    window.requestActivate()
    QTest.qWait(100)
    assert window.property("canSend") and window.property("pendingCount") == 2
    controls = {item.objectName(): item for item in items(window.contentItem()) if item.objectName()}
    for name in ("transferToggle-running", "transferToggle-paused", "transferCancel-running", "transferClear"):
        controls[name].click()
    QTest.keyClick(window, Qt.Key_V, Qt.ControlModifier)
    url = "file:///C:/Example%20file.txt"
    drop(window, url, Qt.MoveAction | Qt.CopyAction, True)
    drop(window, url, Qt.MoveAction, False)
    drop(window, "https://example.com/data", Qt.CopyAction, False)
    window.setProperty("devices", [])
    assert not window.property("canSend")
    drop(window, url, Qt.CopyAction, False)
    QTest.keyClick(window, Qt.Key_V, Qt.ControlModifier)
    assert bridge.calls == [
        ("pause", "running"), ("resume", "paused"), ("cancel", "running"), ("clear", ""),
        ("paste", ADDRESS), ("send", ADDRESS, [QUrl(url)])
    ], bridge.calls
    window.close()
    app.processEvents()
    print("PASS transfer controls, Ctrl+V, copy-only local drops and unavailable target")


if __name__ == "__main__":
    main()
