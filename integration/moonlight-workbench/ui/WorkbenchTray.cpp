#include "WorkbenchTray.hpp"
#include <QGuiApplication>
#include <QIcon>
#include <QImage>
#include <QTimer>

#ifdef Q_OS_WIN
#include <qt_windows.h>
#include <shellapi.h>
#include <windowsx.h>

// This hidden top-level window survives a hidden/minimized Qt window and receives
// TaskbarCreated when Explorer starts again. It never handles remote commands.
struct WorkbenchTray::Native {
    static constexpr UINT Callback = WM_APP + 71;
    static constexpr UINT IconId = 1;
    enum Action : UINT { Show = 1, Session, Exit, Retry };
#ifdef JRC_WORKBENCH_VERIFICATION
    static constexpr auto ClassName = L"giantsRemote.Workbench.Verify.v1";
#else
    static constexpr auto ClassName = L"giantsRemote.Workbench.Tray.v1";
#endif
    WorkbenchTray* tray;
    const UINT taskbarCreated = RegisterWindowMessageW(L"TaskbarCreated");
    const UINT showMessage = RegisterWindowMessageW(L"giantsRemote.ShowWorkbench.v1");
    NOTIFYICONDATAW icon{};
    bool installed = false;
    bool notified = false;
    bool showingMenu = false;

    explicit Native(WorkbenchTray* owner) : tray(owner) {
        WNDCLASSW cls{};
        cls.hInstance = GetModuleHandleW(nullptr);
        cls.lpszClassName = ClassName;
        cls.lpfnWndProc = dispatch;
        if (!RegisterClassW(&cls) && GetLastError() != ERROR_CLASS_ALREADY_EXISTS) return;
        icon.cbSize = sizeof(icon);
        icon.uID = IconId;
        icon.uCallbackMessage = Callback;
        icon.hWnd = CreateWindowExW(WS_EX_TOOLWINDOW, ClassName, L"", WS_POPUP,
                                    0, 0, 0, 0, nullptr, nullptr, cls.hInstance, this);
        if (!icon.hWnd) return;
        const int size = GetSystemMetrics(SM_CXSMICON);
        icon.hIcon = QGuiApplication::windowIcon().pixmap(size, size).toImage().toHICON();
    }

    ~Native() {
        remove();
        if (icon.hIcon) DestroyIcon(icon.hIcon);
        if (icon.hWnd) DestroyWindow(icon.hWnd);
    }

    bool notify(DWORD operation) {
#ifdef JRC_WORKBENCH_VERIFICATION
        // An isolated test desktop has no Explorer. Exercise success and loss
        // without posting notifications to the user's real notification area.
        if (qEnvironmentVariableIsSet("JRC_WORKBENCH_VERIFY_TRAY"))
            return !qEnvironmentVariableIsSet("JRC_WORKBENCH_VERIFY_NO_SHELL");
        if (!qEnvironmentVariableIsSet("JRC_WORKBENCH_VERIFY_NATIVE_TRAY")) return false;
#endif
        return Shell_NotifyIconW(operation, &icon) != FALSE;
    }

    bool ensure() {
        if (!icon.hWnd || !icon.hIcon || tray->exiting) return false;
        icon.uFlags = NIF_MESSAGE | NIF_ICON | NIF_TIP | NIF_SHOWTIP;
        const auto tip = tray->serviceUnavailable ? L"giantsRemote · 本机服务不可用\n右键可重试"
                                      : tray->online ? L"giantsRemote · 本机在线\n单击显示主界面，右键退出"
                                      : L"giantsRemote · 本机未在线\n单击显示主界面，右键退出";
        wcscpy_s(icon.szTip, tip);
        if (installed && notify(NIM_MODIFY)) return true;
        // A scale change can also broadcast TaskbarCreated while the original
        // icon still exists. Reattach only our own HWND + ID in that case.
        installed = notify(NIM_ADD) || notify(NIM_MODIFY);
        if (installed) {
            icon.uVersion = NOTIFYICON_VERSION_4;
            if (!notify(NIM_SETVERSION)) remove();
        }
        return installed;
    }

    void explainOnce() {
        if (notified || !installed) return;
        notified = true;
#ifndef JRC_WORKBENCH_VERIFICATION
        icon.uFlags = NIF_INFO;
        icon.dwInfoFlags = NIIF_NOSOUND | NIIF_INFO;
        wcscpy_s(icon.szInfoTitle, L"giantsRemote 正在后台运行");
        wcscpy_s(icon.szInfo, L"单击托盘图标显示主界面。要停止运行，请右键选择「退出」。");
        notify(NIM_MODIFY);
#endif
    }

    void remove() {
        if (installed) notify(NIM_DELETE);
        installed = false;
    }

    void menu(POINT pt) {
        if (showingMenu || tray->exiting) return;
        HMENU menu = CreatePopupMenu();
        if (!menu) { tray->restore(); return; }
        showingMenu = true;
        AppendMenuW(menu, MF_STRING, Show, L"显示主界面");
        SetMenuDefaultItem(menu, Show, FALSE);
        if (tray->sessionAvailable) AppendMenuW(menu, MF_STRING, Session, L"显示远控窗口");
        if (tray->serviceUnavailable) AppendMenuW(menu, MF_STRING, Retry, L"重试本机服务");
        AppendMenuW(menu, MF_SEPARATOR, 0, nullptr);
        AppendMenuW(menu, MF_STRING, Exit, L"退出");
        if (pt.x == -1 && pt.y == -1) GetCursorPos(&pt);
        UINT action = 0;
#ifdef JRC_WORKBENCH_VERIFICATION
        if (qEnvironmentVariableIsSet("JRC_WORKBENCH_VERIFY_DIR")) {
            auto index = qEnvironmentVariableIntValue("JRC_WORKBENCH_VERIFY_TRAY_MENU");
            if (index == -1) index = GetMenuItemCount(menu) - 1;
            action = GetMenuItemID(menu, index);
        } else
#endif
        {
            SetForegroundWindow(icon.hWnd);
            action = TrackPopupMenuEx(menu, TPM_RETURNCMD | TPM_NONOTIFY | TPM_RIGHTBUTTON |
                                      TPM_RIGHTALIGN | TPM_BOTTOMALIGN, pt.x, pt.y, icon.hWnd, nullptr);
            PostMessageW(icon.hWnd, WM_NULL, 0, 0);
        }
        DestroyMenu(menu);
        showingMenu = false;
        if (action == Show) tray->restore();
        else if (action == Session && tray->sessionAvailable) emit tray->showSession();
        else if (action == Retry && tray->serviceUnavailable) emit tray->retryRequested();
        else if (action == Exit) tray->requestExit();
        else notify(NIM_SETFOCUS);
    }

    static LRESULT CALLBACK dispatch(HWND hwnd, UINT message, WPARAM w, LPARAM l) {
        if (message == WM_NCCREATE) {
            auto* create = reinterpret_cast<CREATESTRUCTW*>(l);
            SetWindowLongPtrW(hwnd, GWLP_USERDATA, reinterpret_cast<LONG_PTR>(create->lpCreateParams));
        }
        auto* self = reinterpret_cast<Native*>(GetWindowLongPtrW(hwnd, GWLP_USERDATA));
        if (!self) return DefWindowProcW(hwnd, message, w, l);
        auto* owner = self->tray;
        if (message && message == self->taskbarCreated) {
            // Never leave a hidden workbench inaccessible after Explorer restarts.
            self->installed = false;
            QTimer::singleShot(0, owner, [self] {
                if (!self->ensure() && self->tray->mainWindow && !self->tray->mainWindow->isVisible())
                    self->tray->restore();
            });
            return 0;
        }
        if (message && message == self->showMessage && !owner->exiting) {
            QTimer::singleShot(0, owner, &WorkbenchTray::restore);
            return 1;
        }
        if (message == Callback && HIWORD(l) == IconId && self->installed) {
            switch (LOWORD(l)) {
            case NIN_SELECT:
            case NIN_KEYSELECT:
            case NIN_BALLOONUSERCLICK:
            case WM_LBUTTONDBLCLK:
                QTimer::singleShot(0, owner, &WorkbenchTray::restore);
                break;
            case WM_CONTEXTMENU:
                self->menu({GET_X_LPARAM(w), GET_Y_LPARAM(w)});
                break;
            }
            return 0;
        }
        if (message == WM_POWERBROADCAST && w == PBT_APMRESUMEAUTOMATIC && !owner->exiting) {
            QTimer::singleShot(0, owner, &WorkbenchTray::resumed);
            return TRUE;
        }
        if (message == WM_CLOSE) return 0;
        if (message == WM_ENDSESSION && w) self->remove();
        return DefWindowProcW(hwnd, message, w, l);
    }
};
#else
struct WorkbenchTray::Native {
    explicit Native(WorkbenchTray*) {}
    bool ensure() { return false; }
    void remove() {}
    void explainOnce() {}
};
#endif

WorkbenchTray::WorkbenchTray(QObject* parent) : QObject(parent) {}
WorkbenchTray::~WorkbenchTray() = default;

void WorkbenchTray::attach(QWindow* window) {
    if (!window || native) return;
    mainWindow = window;
    native = std::make_unique<Native>(this);
    native->ensure();
    connect(qGuiApp, &QCoreApplication::aboutToQuit, this, [this] {
        exiting = true;
        native->remove();
    });
}

void WorkbenchTray::setOnline(bool value) {
    if (online == value) return;
    online = value;
    if (native && !native->ensure() && mainWindow && !mainWindow->isVisible()) restore();
}

void WorkbenchTray::setServiceUnavailable(bool value) {
    if (serviceUnavailable == value) return;
    serviceUnavailable = value;
    if (native && !native->ensure() && mainWindow && !mainWindow->isVisible()) restore();
}

bool WorkbenchTray::hideToTray() {
    if (!mainWindow || !native) return false;
    if (!native->ensure()) {
        if (!mainWindow->isVisible()) restore();
        return false;
    }
    if (mainWindow->isVisible()) {
        maximized = mainWindow->windowStates().testFlag(Qt::WindowMaximized);
        // A separate remote window may be the last visible window to close.
        QGuiApplication::setQuitOnLastWindowClosed(false);
        mainWindow->hide();
        native->explainOnce();
    }
    return true;
}

void WorkbenchTray::restore() {
    if (exiting || !mainWindow) return;
    if (!mainWindow->isVisible() || mainWindow->windowState() == Qt::WindowMinimized) {
        if (maximized || mainWindow->windowStates().testFlag(Qt::WindowMaximized)) mainWindow->showMaximized();
        else mainWindow->showNormal();
    }
    maximized = false;
    mainWindow->raise();
    mainWindow->requestActivate();
}

void WorkbenchTray::requestExit() {
    if (exiting) return;
    exiting = true;
    native->remove();
    // Leave the native menu loop before shutting down Qt, the stream and the host.
    QTimer::singleShot(0, this, &WorkbenchTray::exitRequested);
}
