"""Run python integration/moonlight-workbench/verification/transfer_ui.py with PySide6 >= 6.11.

Offscreen QML regression test. The mock bridge never reads the clipboard, files or network.
"""
import os
from pathlib import Path
from time import monotonic

os.environ["QT_QPA_PLATFORM"] = "offscreen"
os.environ["QT_QUICK_BACKEND"] = "software"

from PySide6.QtCore import QMimeData, QObject, QPoint, QPointF, Property, Qt, QUrl, Signal, Slot
from PySide6.QtGui import QDragEnterEvent, QDropEvent, QFont, QFontDatabase, QGuiApplication
from PySide6.QtQml import QQmlAbstractUrlInterceptor, QQmlComponent, QQmlEngine
from PySide6.QtQuick import QQuickWindow
from PySide6.QtTest import QTest

UI = Path(__file__).resolve().parents[1] / "ui"
ADDRESS = "100.64.0.10"
TABLET_ADDRESS = "100.64.0.2"
CUSTOM = "3c661602-2aa8-4f12-8bae-d0f20fc00f2a"


class Icons(QQmlAbstractUrlInterceptor):
    def intercept(self, url, kind):
        if url.toString().startswith("qrc:/jrc/icons/"):
            return QUrl.fromLocalFile(str(UI / "icons" / url.fileName()))
        return url


class Bridge(QObject):
    stateChanged = Signal()
    transferChanged = Signal()
    transferBrowser = Signal("QVariantMap")

    def __init__(self):
        super().__init__()
        self._state = dict(loggedIn=True, online=True, fileReady=True, fileProofVersions={})
        self.calls = []
        self.pages = []
        self.jobs = [dict(id=phase, state=phase, name="example.txt", address=ADDRESS,
                          incoming=phase in ("paused", "completed"), total=1024, bytes=768, speed=12, eta=22)
                     for phase in ("running", "paused", "completed")]

    @Property("QVariantMap", notify=stateChanged)
    def state(self):
        return self._state

    def update_state(self, **changes):
        self._state = dict(self._state, **changes)
        self.stateChanged.emit()

    @Property("QVariantMap", notify=transferChanged)
    def transferState(self):
        return {"inbox": "D:/Example/Received", "customInbox": True, "jobs": self.jobs}

    @Slot(str, "QVariantList", str, str, str, result=bool)
    def sendFiles(self, address, urls, target, inbox, destination):
        assert (address, target) in ((ADDRESS, "fixture"), (TABLET_ADDRESS, "tablet"))
        self.calls.append(("send", address, urls, inbox) + ((destination,) if destination else ()))
        return True

    @Slot(str, str, str, str, result=bool)
    def pasteFiles(self, address, target, inbox, destination):
        assert (address, target) in ((ADDRESS, "fixture"), (TABLET_ADDRESS, "tablet"))
        self.calls.append(("paste", address, inbox) + ((destination,) if destination else ()))
        return True

    @Slot(str, str, int, str, str, str, result=bool)
    def browseFiles(self, side, path, offset, address, target, serial):
        self.pages.append(dict(side=side, path=path, offset=offset, address=address, target=target, serial=serial))
        return True

    @Slot(bool, str, "QVariantList", str, str, str, result=bool)
    def transferPaths(self, pull, address, paths, target, inbox, destination):
        self.calls.append(("pull" if pull else "push", address, paths, target, inbox, destination))
        return True

    @Slot(str, result=bool)
    def openInbox(self, job_id):
        self.calls.append(("open", job_id))
        return True

    @Slot(result=bool)
    def resetInbox(self):
        self.calls.append(("reset",))
        return True

    @Slot(QUrl, result=bool)
    def chooseInbox(self, folder):
        self.calls.append(("choose", folder))
        return True

    @Slot(str, str, result=bool)
    def transferAction(self, action, job_id):
        self.calls.append((action, job_id))
        return True


def drop(window, url, actions, expected):
    mime = QMimeData()
    mime.setUrls([QUrl(u) for u in url] if isinstance(url, list) else [QUrl(url)])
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


def wait_for(predicate, reason):
    deadline = monotonic() + 2
    while not predicate() and monotonic() < deadline:
        QTest.qWait(10)
    assert predicate(), reason


def check_cold_start(component, theme, device, tablet):
    """Only a read of the same directory may be retried when a service becomes ready."""
    bridge = Bridge()
    bridge.update_state(online=False)  # The file listener starts before the capture service.
    peer = dict(device, host=True, files=True, port=47989, certificate="a" * 64)
    other = dict(peer, id="other", address="100.64.2.13", certificate="b" * 64)
    window = component.createWithInitialProperties({"theme": theme, "access": bridge, "devices": [other]})
    assert isinstance(window, QQuickWindow), component.errorString()
    pairs = []
    window.pairForBrowsing.connect(pairs.append)
    controls = {item.objectName(): item for item in items(window.contentItem()) if item.objectName()}
    remote = controls["transferRemotePane"]
    picker = controls["transferDestination"]
    seen = set()
    sync_error = "文件授权尚未同步，请刷新设备列表。"

    def pages(side="remote"):
        return [row for row in bridge.pages if row["side"] == side]

    def fresh(previous, target=peer, path="@resume", side="remote"):
        wait_for(lambda: len(pages(side)) > previous, f"missing {side} browse after request {previous}")
        QTest.qWait(30)
        found = pages(side)
        assert len(found) == previous + 1, found
        request = found[-1]
        assert request["serial"] and request["serial"] not in seen
        seen.add(request["serial"])
        assert (request["target"], request["address"], request["path"], request["offset"]) == (
            target["id"] if side == "remote" else "", target["address"] if side == "remote" else "", path, 0
        ), request
        assert not pairs and not bridge.calls
        return request

    def reply(request, error="", **extra):
        if request["path"] == "@resume": request = dict(request, path="")
        rows = [] if error else [dict(name="C:", path="C:\\", directory=True, size=0)]
        bridge.transferBrowser.emit(dict(request, entries=rows, parent="", more=False, error=error, **extra))
        QTest.qWait(25)

    def quiet(count):
        QTest.qWait(100)
        assert len(pages()) == count and not pairs and not bridge.calls, (bridge.pages, pairs, bridge.calls)

    # The selected device is still filtered out. Reusing its address, or its
    # ID at another address, must not unlock either direction of the transfer.
    window.openFor(ADDRESS, peer["id"], False)
    reply(fresh(0, side="local"))
    assert window.property("targetId") == peer["id"]
    for mismatch in (dict(other, address=ADDRESS), dict(peer, address=other["address"])):
        window.setProperty("devices", [mismatch])
        quiet(0)
        assert not window.property("canSend") and not window.property("canPull")
        assert not window.property("destination")
    window.setProperty("devices", [peer, other])
    first = fresh(0)
    assert not window.property("canSend") and not window.property("destination")
    reply(first, sync_error)
    assert remote.property("message") == sync_error

    # A readiness event can land after the failed response. Unrelated changes
    # and re-announcing a known version do not authorize another attempt.
    bridge.update_state(fileProofVersions={"other": 1})
    quiet(1)
    bridge.update_state(online=True)
    second = fresh(1)
    reply(second, sync_error)
    bridge.update_state(online=True, fileProofVersions={"other": 2})
    quiet(2)
    bridge.update_state(fileProofVersions={"other": 2, "fixture": 1})
    third = fresh(2)
    reply(third, sync_error)
    bridge.update_state(fileProofVersions={"other": 3, "fixture": 1})
    quiet(3)
    bridge.update_state(fileProofVersions={"other": 3, "fixture": 2})
    successful = fresh(3)
    bridge.update_state(online=False)
    bridge.update_state(online=True)
    reply(successful)
    assert remote.property("interactive") and not remote.property("message")
    bridge.update_state(fileProofVersions={"fixture": 3})
    quiet(4)

    # A new generation can also arrive while the previous browse is in flight.
    controls["transferRemoteRefresh"].click()
    old = fresh(4, path="")
    bridge.update_state(fileProofVersions={"fixture": 4})
    bridge.update_state(fileProofVersions={"fixture": 4})
    reply(old, sync_error)
    renewed = fresh(5, path="")
    reply(old, "已过期", pairRequired=True)
    assert remote.property("serial") == renewed["serial"] and not pairs
    reply(renewed)
    quiet(6)
    assert len(pages("local")) == 1

    # A desktop service restart retains the peer's identity and certificate.
    # The file listener can still offer direct delivery while the host starts.
    window.setProperty("devices", [dict(peer, host=False), other])
    quiet(6)
    controls["transferRemoteRefresh"].click()
    pending = fresh(6, path="")
    reply(pending, "设备服务正在准备。")
    assert window.property("canSend")
    window.setProperty("devices", [peer, other])
    reply(fresh(7, path=""))
    assert remote.property("interactive")
    quiet(8)

    # Going offline invalidates the old page. Reconnect the same selected
    # Windows device without opening the window again or choosing a new row.
    controls["transferRemoteRefresh"].click()
    stale = fresh(8, path="")
    window.setProperty("devices", [dict(peer, online=False), other])
    quiet(9)
    assert not remote.property("available") and not window.property("canSend")
    window.setProperty("devices", [peer, other])
    current = fresh(9)
    reply(stale, sync_error, pairRequired=True)
    assert remote.property("serial") == current["serial"] and not pairs
    reply(current)
    assert remote.property("interactive")

    # The local helper starts up again. Both panes must get new serials.
    bridge.update_state(fileReady=False, online=False, fileProofVersions={})
    assert not controls["transferLocalPane"].property("available") and not remote.property("available")
    bridge.update_state(fileReady=True, online=True, fileProofVersions={"fixture": 5})
    reply(fresh(1, side="local"))
    reply(fresh(10))
    quiet(11)

    # Switch explicitly to another device during a refresh. Neither the old
    # failure nor new proof data for the old device may trigger any action.
    controls["transferRemoteRefresh"].click()
    stale = fresh(11, path="")
    picker.activated.emit(1)
    current = fresh(12, other)
    reply(stale, sync_error, pairRequired=True)
    assert remote.property("serial") == current["serial"]
    reply(current, sync_error)
    bridge.update_state(fileProofVersions={"fixture": 6})
    quiet(13)
    assert window.property("destination") == other["address"]
    # A pending directory edit belongs to the user. Do not replace it with
    # the old path when the target's proof becomes available.
    path_field = controls["transferRemotePath"]
    path_field.setProperty("text", r"E:\Pending")
    bridge.update_state(fileProofVersions={"fixture": 6, "other": 4})
    quiet(13)
    assert path_field.property("text") == r"E:\Pending"

    # A foreground iPad may be absent from the transfer list until the next
    # signed poll. An explicit selection cancels the pending device hint.
    shared = dict(tablet, tabletShare=True)
    window.openFor(TABLET_ADDRESS, "tablet", False)
    assert window.property("targetId") == "tablet" and not window.property("canSend")
    picker.activated.emit(0)
    reply(fresh(13))
    window.setProperty("devices", [shared, peer, other])
    quiet(14)
    assert window.property("targetId") == peer["id"] and window.property("destination") == ADDRESS
    window.setProperty("devices", [peer, other])
    window.openFor(TABLET_ADDRESS, "tablet", False)
    window.setProperty("devices", [shared, peer, other])
    tablet_page = fresh(14, shared, "/")
    assert window.property("canSend") and window.property("destination") == TABLET_ADDRESS
    window.close()
    reply(tablet_page, sync_error, pairRequired=True)
    bridge.update_state(fileProofVersions={"fixture": 7})
    quiet(15)
    assert not window.isVisible() and not remote.property("busy")


def check_browser(engine, window, bridge, device, tablet):
    """Exercise real Qt delegates against asynchronous, deliberately reordered pages."""
    def control(key):
        return next(item for item in items(window.contentItem()) if item.objectName() == "transfer" + key)

    def latest(side):
        return next(p for p in reversed(bridge.pages) if p["side"] == side)

    def reply(request, entries=(), parent="", more=False, error="", **extra):
        bridge.transferBrowser.emit(dict(request, parent=parent, entries=list(entries), more=more, error=error, **extra))
        QTest.qWait(25)

    def entry(name, path, folder=True):
        return dict(name=name, path=path, directory=folder, size=0 if folder else 8589934592)

    bridge.calls.clear()
    window.setProperty("devices", [device, tablet])
    window.setProperty("targetId", "fixture")
    QTest.qWait(45)
    local, remote = control("LocalPane"), control("RemotePane")
    window.hide()
    window.show()
    QTest.qWait(50)
    assert local.x() < local.width() and local.mapToScene(QPointF(0, 0)).x() < remote.mapToScene(QPointF(0, 0)).x()
    paths = {}
    for side, drive in (("local", "C:\\"), ("remote", "D:\\")):
        key = side.title()
        page = latest(side)
        assert page["path"] == "@resume" and page["offset"] == 0
        if side == "remote":
            reply(page, error="同步中", retryRead=True)
            assert not remote.property("message") and not window.property("canSend")
            assert latest(side)["serial"] != page["serial"] and not bridge.calls
            page = latest(side)
        desktop = drive + "Desktop"
        reply(dict(page, path=desktop), parent=drive)
        assert control(key + "Path").property("text") == desktop
        control(key + "Root").click()
        page = latest(side)
        assert page["path"] == ""
        assert page["target"] == ("fixture" if side == "remote" else "")
        assert page["address"] == (ADDRESS if side == "remote" else "")
        reply(page, [entry(drive, drive)])
        row = control(key + "Entry-0")
        pos = row.mapToScene(QPointF(45, row.height() / 2)).toPoint()
        QTest.mouseDClick(window, Qt.LeftButton, Qt.NoModifier, pos)
        QTest.qWait(30)
        assert latest(side)["path"] == drive
        folder = drive + "Data"
        reply(latest(side), [entry("Data", folder)])
        assert control(key + "Pane").property("drive")
        assert not window.property("canPull" if side == "local" else "canSend")
        control(key + "Open-0").click()
        assert latest(side)["path"] == folder
        paths[side] = [folder + "\\资料", folder + "\\文档 #1%.txt", folder + "\\archive.zip"]
        reply(latest(side), [entry("资料", paths[side][0]), entry("文档 #1%.txt", paths[side][1], False)], drive, True)
        assert control(key + "Path").property("text") == folder
        control(key + "Entry-0").click()
        control(key + "Entry-1").click()
        control(key + "Next").click()
        assert latest(side)["offset"] == 2  # actual short page, not a guessed page size
        reply(latest(side), [entry("archive.zip", paths[side][2], False)], drive)
        control(key + "Entry-0").click()
        control(key + "Previous").click()
        assert latest(side)["offset"] == 0
        reply(latest(side), [entry("资料", paths[side][0]), entry("文档 #1%.txt", paths[side][1], False)], drive, True)
        assert control(key + "Pane").property("selected").toVariant() == paths[side]

    assert not bridge.calls and control("SendSelection").isEnabled() and control("PullSelection").isEnabled()
    assert control("SendPath").property("folder") == r"D:\Data"
    assert control("PullPath").property("folder") == r"C:\Data"
    control("SendSelection").click()
    control("PullSelection").click()
    assert not control("SendSelection").isEnabled() and not control("PullSelection").isEnabled()
    control("Paste").click()
    url = "file:///C:/Example%20file.txt"
    drop(window, url, Qt.CopyAction, True)
    assert bridge.calls == [
        ("push", ADDRESS, paths["local"], "fixture", "", r"D:\Data"),
        ("pull", ADDRESS, paths["remote"], "fixture", "", r"C:\Data"),
        ("paste", ADDRESS, "", r"D:\Data"),
        ("send", ADDRESS, [QUrl(url)], "", r"D:\Data"),
    ], bridge.calls
    bridge.calls.clear()
    field = control("RemotePath")
    field.forceActiveFocus()
    assert not window.findChild(QObject, "transferPasteShortcut").property("enabled")
    field.setProperty("text", r"D:\New #2")
    assert not window.property("canSend")
    QTest.keyClick(window, Qt.Key_Return)
    pending = latest("remote")
    assert pending["path"] == r"D:\New #2"
    bridge.transferChanged.emit()
    assert remote.property("busy")
    control("RemoteRoot").click()
    assert latest("remote")["serial"] != pending["serial"]
    reply(pending, [entry("stale", r"D:\stale")])
    assert remote.property("busy")
    reply(latest("remote"), [entry("D:\\", "D:\\")])
    assert field.property("text") == "" and not remote.property("busy")
    control("LocalUp").click()
    assert latest("local")["path"] == "C:\\"
    reply(latest("local"), [entry("Data", r"C:\Data")])
    control("LocalRoot").click()
    reply(latest("local"), [entry("C:\\", "C:\\")])
    control("RemoteRefresh").click()
    old = latest("remote")
    window.setProperty("targetId", "tablet")
    QTest.qWait(30)
    reply(old, [entry("wrong peer", "D:\\")])
    assert remote.property("path") == "" and not remote.property("available")
    assert window.property("canSend") and not window.property("canPull")
    assert "共享给此设备" in control("RemoteMessage").property("text")
    window.setProperty("devices", [device, dict(tablet, tabletShare=True)])
    QTest.qWait(30)
    assert latest("remote")["path"] == "/" and latest("remote")["target"] == "tablet"
    reply(latest("remote"), [entry("A", "/A", False), entry("B", "/B", False)])
    control("RemoteEntry-0").click()
    control("RemoteEntry-1").click()
    assert remote.property("selected").toVariant() == ["/B"]
    control("PullSelection").click()
    control("Paste").click()
    assert bridge.calls == [("pull", TABLET_ADDRESS, ["/B"], "tablet", "", ""),
                            ("paste", TABLET_ADDRESS, "", "/")], bridge.calls
    window.setProperty("devices", [device, tablet])
    assert not remote.property("available") and not remote.property("selected").toVariant()
    assert not window.property("sendDirectory") and window.property("canSend")
    control("ToggleJobs").click()
    assert not control("Jobs").isVisible()
    control("ToggleJobs").click()
    assert control("Jobs").isVisible()
    bridge.calls.clear()
    check_pairing(engine, window, bridge, device, tablet, control, latest, reply)
    window.close()
    QTest.qWait(30)
    assert not local.property("path") and not remote.property("path")
    assert not local.property("busy") and not remote.property("busy")


def check_pairing(engine, window, bridge, device, tablet, control, latest, reply):
    # Run the workbench's actual QML pairing functions. The synthetic computer
    # and account interfaces can't reach a network or launch a real desktop.
    src = (UI / "Workbench.qml").read_text(encoding="utf-8")
    functions = []
    for name in ("hostAddress", "accountDevice", "refreshSelection", "pairForBrowsing", "connectToSelected",
                 "advancePairing", "finishPairing", "onPairingCompleted"):
        start = src.index("function " + name + "(")
        end = src.index("\n        }" if name == "onPairingCompleted" else "\n    }", start)
        functions.append(src[start:end] + "\n}")
    qml = """
import QtQuick
Item {
    id: workbench
    required property var transfers
    property string pairingId
    property string filePairSerial
    property bool pairingDesktop
    property string pairingAddress
    property string pairingCertificate
    property string pairingCode
    property double pairingDeadline
    property bool pairingNativeStarted
    property string notice
    property bool controlMode
    property bool connecting
    property bool reconnecting
    property bool localUnavailable
    property bool hasDevice: true
    property string selectedId: "tablet"
    property var selection: ({})
    property var accountDevices: transfers.devices
    property int launches
    property int requests
    property int nativeCalls
    property bool activeStream
    property bool paired
    property bool known
    property bool wrongCertificate
    property bool ready: true
    QtObject {
        id: remoteSession
        property bool running: workbench.activeStream
        property bool connected: workbench.activeStream
    }
    QtObject {
        id: computers
        function workbenchDeviceAtAddress(address, port, certificate) {
            return workbench.ready ? { row: 3, paired: workbench.paired, hasCertificate: workbench.known,
                online: true, certificate: certificate } : {}
        }
        function generatePinString() { return "0000" }
        function pairAccountComputer(row, pin, certificate) { workbench.nativeCalls++ }
    }
    QtObject {
        id: access
        property bool busy
        property var state: ({loggedIn: true})
        function request(cmd) {
            if (cmd.command === "pair-peer") {
                workbench.requests++
                state = {loggedIn: true, readyPair: {address: cmd.address, pin: cmd.pin,
                         serverCertificate: workbench.wrongCertificate ? "wrong" : workbench.pairingCertificate}}
            }
            return true
        }
    }
    function discoverAccountDevices() {}
    function launchDesktop(automatic) { launches++ }
""" + "\n".join(functions) + "\n}"
    component = QQmlComponent(engine)
    component.setData(qml.encode(), QUrl())
    auth = component.createWithInitialProperties({"transfers": window})
    assert auth, component.errorString()
    window.pairForBrowsing.connect(auth.pairForBrowsing)
    windows = dict(device, host=True, files=True, port=47989, certificate="a" * 64)
    window.setProperty("devices", [windows, tablet])
    window.setProperty("targetId", "fixture")
    QTest.qWait(45)
    first = latest("remote")
    reply(first, error="权限不足")
    assert auth.property("requests") == 0 and window.property("canSend")

    def need_pair():
        control("RemoteRefresh").click()
        page = latest("remote")
        reply(page, error="尚未配对", pairRequired=True)
        return page

    for blocker in ("activeStream", "known"):
        auth.setProperty(blocker, True)
        need_pair()
        assert auth.property("requests") == 0 and not auth.property("pairingId")
        assert window.property("canSend") and not control("RemotePane").property("busy")
        count = len(bridge.pages)
        bridge.update_state(fileProofVersions={"fixture": 1 if blocker == "activeStream" else 2})
        bridge.update_state(online=False)
        bridge.update_state(online=True)
        QTest.qWait(100)
        assert len(bridge.pages) == count and auth.property("requests") == 0 and not bridge.calls
        auth.setProperty(blocker, False)
    auth.setProperty("wrongCertificate", True)
    need_pair()
    auth.advancePairing(False)
    assert not auth.property("pairingId") and auth.property("nativeCalls") == 0
    count = len(bridge.pages)
    bridge.update_state(fileProofVersions={"fixture": 3})
    QTest.qWait(100)
    assert len(bridge.pages) == count and auth.property("requests") == 1 and not bridge.calls
    auth.setProperty("wrongCertificate", False)
    auth.setProperty("ready", False)
    need_pair()
    assert auth.property("pairingId") == "fixture" and not window.property("canSend")
    auth.setProperty("ready", True)
    auth.advancePairing(False)
    auth.advancePairing(False)
    assert auth.property("nativeCalls") == 1
    window.setProperty("targetId", "tablet")
    auth.onPairingCompleted("")
    assert not auth.property("pairingId") and auth.property("launches") == 0
    window.setProperty("targetId", "fixture")
    QTest.qWait(35)
    first = latest("remote")
    reply(first, error="尚未配对", pairRequired=True)
    auth.advancePairing(False)
    assert auth.property("nativeCalls") == 2
    auth.setProperty("paired", True)
    auth.onPairingCompleted("")
    assert latest("remote")["serial"] != first["serial"] and latest("remote")["target"] == "fixture"
    assert auth.property("selectedId") == "tablet" and auth.property("launches") == 0
    reply(latest("remote"), error="未授权", pairRequired=True)
    assert not auth.property("pairingId") and not control("RemotePane").property("busy")
    count = len(bridge.pages)
    bridge.update_state(fileProofVersions={"fixture": 4})
    QTest.qWait(100)
    assert len(bridge.pages) == count and auth.property("launches") == 0
    assert auth.property("nativeCalls") == 2 and not bridge.calls
    auth.setProperty("selectedId", "fixture")
    auth.refreshSelection()
    auth.connectToSelected(True)
    assert auth.property("launches") == 1  # only an explicit desktop action opens the viewer
    window.pairForBrowsing.disconnect(auth.pairForBrowsing)


def main():
    app = QGuiApplication([])
    if os.environ.get("WINDIR"):
        font = Path(os.environ["WINDIR"]) / "Fonts" / "msyh.ttc"
        if font.is_file() and QFontDatabase.addApplicationFont(str(font)) >= 0:
            app.setFont(QFont("Microsoft YaHei UI"))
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
    assert not window.property("canSend") and window.property("pendingCount") == 2
    for request in list(bridge.pages):
        assert request["path"] == "@resume"
        bridge.transferBrowser.emit(dict(request, path="", entries=[], parent="", more=False, error=""))
    assert window.property("canSend")
    controls = {item.objectName(): item for item in items(window.contentItem()) if item.objectName()}
    assert controls["transferPickFolder"].isEnabled() and not window.property("picking")
    for name in ("transferToggle-running", "transferToggle-paused", "transferCancel-running", "transferClear"):
        controls[name].click()
    QTest.keyClick(window, Qt.Key_V, Qt.ControlModifier)
    url = "file:///C:/Example%20file.txt"
    drop(window, url, Qt.MoveAction | Qt.CopyAction, True)
    drop(window, url, Qt.MoveAction, False)
    drop(window, "https://example.com/data", Qt.CopyAction, False)
    assert not controls["transferRemoteInbox"].isVisible()
    assert "D:/Example/Received" in controls["transferLocalInbox"].property("text")
    chooser = window.findChild(QObject, "transferInboxDialog")
    folder = QUrl.fromLocalFile(str(UI))  # QML's offscreen dialog needs a real folder.
    controls["transferChooseInbox"].click()
    QTest.qWait(80)
    assert window.property("picking")
    chooser.reject()
    QTest.qWait(80)
    controls["transferChooseInbox"].click()
    QTest.qWait(80)
    assert chooser.setProperty("selectedFolder", folder)
    chooser.accept()
    QTest.qWait(80)
    assert not window.property("picking")
    for name in ("transferOpenInbox", "transferOpen-completed", "transferResetInbox"):
        controls[name].click()
    device = {"id": "fixture", "name": "Fixture", "address": ADDRESS, "online": True}
    window.setProperty("devices", [dict(device, fileInbox=CUSTOM)])
    picker = controls["transferRemoteInbox"]
    assert picker.isVisible() and picker.property("currentIndex") == 0
    drop(window, url, Qt.CopyAction, True)
    picker.activated.emit(1)
    assert picker.property("currentIndex") == 1
    QTest.keyClick(window, Qt.Key_V, Qt.ControlModifier)
    window.setProperty("targetId", "")
    window.setProperty("targetId", "fixture")
    assert picker.property("currentIndex") == 0
    window.setProperty("pickedId", "fixture")
    window.setProperty("pickedInbox", CUSTOM)
    window.setProperty("devices", [dict(device, fileInbox="default")])
    assert not window.sendPicked([QUrl(url)])  # peer changed directory while picking files
    drop(window, url, Qt.CopyAction, True)
    window.setProperty("devices", [dict(device, fileInbox="unavailable")])
    assert not window.property("canSend")
    drop(window, url, Qt.CopyAction, False)
    picker.activated.emit(1)
    assert window.property("canSend")
    window.setProperty("devices", [])
    assert not window.property("canSend")
    drop(window, url, Qt.CopyAction, False)
    QTest.keyClick(window, Qt.Key_V, Qt.ControlModifier)
    assert bridge.calls == [
        ("pause", "running"), ("resume", "paused"), ("cancel", "running"), ("clear", ""),
        ("paste", ADDRESS, ""), ("send", ADDRESS, [QUrl(url)], ""),
        ("choose", folder), ("open", ""), ("open", "completed"), ("reset",),
        ("send", ADDRESS, [QUrl(url)], CUSTOM), ("paste", ADDRESS, "default"),
        ("send", ADDRESS, [QUrl(url)], "default")
    ], bridge.calls
    bridge.calls.clear()
    tablet = dict(id="tablet", name="iPad", address=TABLET_ADDRESS, online=True,
                  host=False, files=False, tabletFiles=True, fileInbox=CUSTOM)
    window.setProperty("devices", [device, tablet])
    window.openFor(TABLET_ADDRESS, "tablet", True)
    QTest.qWait(100)
    selector = window.findChild(QObject, "transferFileDialog")
    assert window.property("picking") and selector.property("visible")
    assert window.property("tablet") and window.property("targetId") == "tablet"
    assert not bridge.calls
    # The offscreen file picker exposes selectedFiles as read-only. Click a real
    # delegate, then exercise its multi-URL dispatch separately below.
    assert selector.setProperty("currentFolder", QUrl.fromLocalFile(str(UI / "icons")))
    QTest.qWait(150)
    popup, entry = next((w, item) for w in app.allWindows() if hasattr(w, "contentItem")
                        for item in items(w.contentItem()) if item.objectName() == "fileDialogDelegate0")
    selected = [entry.property("file")]
    QTest.mouseClick(popup, Qt.LeftButton, Qt.NoModifier, entry.mapToScene(QPointF(10, entry.height() / 2)).toPoint())
    assert selector.property("selectedFiles") == selected
    selector.accept()
    QTest.qWait(80)
    assert not window.property("picking") and window.property("canSend")
    assert bridge.calls == [("send", TABLET_ADDRESS, selected, CUSTOM)], bridge.calls
    bridge.calls.clear()
    selected = [QUrl.fromLocalFile(str(UI / name)) for name in ("TransferWindow.qml", "TransferBridge.hpp")]
    assert window.sendPicked(selected)
    assert not controls["transferPickFolder"].isEnabled()
    assert controls["transferPickFiles"].isEnabled() and controls["transferPaste"].isEnabled()
    assert "iPad" in controls["transferHint"].property("text")
    assert picker.isVisible() and picker.property("currentIndex") == 0
    window.requestActivate()
    QTest.qWait(40)
    QTest.keyClick(window, Qt.Key_V, Qt.ControlModifier)
    drop(window, selected, Qt.CopyAction, True)
    drop(window, selected, Qt.MoveAction, False)
    drop(window, [url, "https://example.com/data"], Qt.CopyAction, False)
    window.setProperty("devices", [dict(tablet, fileInbox="unavailable")])
    assert not window.property("canSend")
    drop(window, url, Qt.CopyAction, False)
    picker.activated.emit(1)
    drop(window, url, Qt.CopyAction, True)
    assert bridge.calls == [
        ("send", TABLET_ADDRESS, selected, CUSTOM), ("paste", TABLET_ADDRESS, CUSTOM),
        ("send", TABLET_ADDRESS, selected, CUSTOM), ("send", TABLET_ADDRESS, [QUrl(url)], "default"),
    ], bridge.calls
    window.setProperty("devices", [dict(tablet, online=False)])
    assert not window.property("canSend") and "前台" in controls["transferHint"].property("text")
    drop(window, url, Qt.CopyAction, False)
    window.setProperty("devices", [dict(tablet, tabletFiles=False)])
    assert not window.property("canSend")
    window.setProperty("devices", [device, tablet])
    window.setProperty("targetId", "fixture")
    assert controls["transferPickFolder"].isEnabled() and not window.property("tablet")

    # Active jobs are visible in both directions without blocking any other file controls.
    bridge.calls.clear()
    bridge.jobs = [dict(id=key, state=phase, tablet=True, name="example.txt", address=TABLET_ADDRESS,
                        incoming=incoming, total=1024, bytes=768, speed=12, eta=22)
                   for key, phase, incoming in (("in", "running", True), ("out", "queued", False),
                                                ("saved", "completed", True))]
    bridge.transferChanged.emit()
    QTest.qWait(80)
    controls = {item.objectName(): item for item in items(window.contentItem()) if item.objectName()}
    assert window.property("pendingCount") == 2 and not window.property("picking") and not bridge.calls
    for job in ("in", "out"):
        assert not controls["transferToggle-" + job].isVisible()
        assert not controls["transferOpen-" + job].isVisible()
        cancel = controls["transferCancel-" + job]
        assert cancel.isVisible() and cancel.property("text") == "取消"
        cancel.click()
    assert not controls["transferCancel-saved"].isVisible()
    assert controls["transferOpen-saved"].isVisible()
    controls["transferOpen-saved"].click()
    assert bridge.calls == [("cancel", "in"), ("cancel", "out"), ("open", "saved")]
    check_browser(engine, window, bridge, device, tablet)
    check_cold_start(component, theme, device, tablet)
    app.processEvents()
    print("PASS Windows and foreground iPad direct sends, multiple files, Ctrl+V, drops, inbox fallback and job actions")
    print("PASS two-pane directories, path editing, paging, stale replies, selected transfers and file-only pairing")
    print("PASS cold-start readiness, proof generations, filtered peers, service restarts and no operation replay")


if __name__ == "__main__":
    main()
