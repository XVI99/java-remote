#include "WorkbenchInputProbe.hpp"
#include "streaming/streamutils.h"

#include <Limelight.h>
#include <QDir>
#include <QFile>
#include <QJsonArray>
#include <QJsonDocument>
#include <QJsonObject>
#include <algorithm>
#include <cmath>
#include <vector>
#ifdef _WIN32
#include <windows.h>
#include <string_view>
#endif

namespace {
constexpr Uint8 verificationKey = 0x5E;
constexpr Uint32 verificationMouse = 0x4A5243;

#ifdef _WIN32
HWND verificationHwnd(SDL_Window* window)
{
    if (SDL_GetKeyboardFocus() != window) return nullptr;
    HWND handle = GetForegroundWindow();
    DWORD owner = 0;
    wchar_t title[96]{};
    if (!handle || !GetWindowThreadProcessId(handle, &owner) || owner != GetCurrentProcessId() ||
            !GetWindowTextW(handle, title, sizeof(title) / sizeof(title[0]))) return nullptr;
    const std::wstring_view name(title);
    if (name.rfind(L"giantsRemote · 控制模式", 0) != 0 && name.rfind(L"giantsRemote · 观看模式", 0) != 0) return nullptr;
    return handle;
}
#endif

void enqueueKey(SDL_Window* window, SDL_Scancode code, bool pressed, SDL_Keymod modifiers = KMOD_NONE)
{
    SDL_Event event{};
    event.type = pressed ? SDL_KEYDOWN : SDL_KEYUP;
    event.key.windowID = SDL_GetWindowID(window);
    event.key.state = pressed ? SDL_PRESSED : SDL_RELEASED;
    event.key.padding2 = verificationKey;
    event.key.keysym.scancode = code;
    event.key.keysym.sym = SDL_GetKeyFromScancode(code);
    event.key.keysym.mod = modifiers;
    SDL_PushEvent(&event);
}

void enqueueButton(SDL_Window* window, SDL_Point point, Uint8 button, bool pressed)
{
    SDL_Event event{};
    event.type = pressed ? SDL_MOUSEBUTTONDOWN : SDL_MOUSEBUTTONUP;
    event.button.windowID = SDL_GetWindowID(window);
    event.button.which = verificationMouse;
    event.button.button = button;
    event.button.state = pressed ? SDL_PRESSED : SDL_RELEASED;
    event.button.clicks = 1;
    event.button.x = point.x;
    event.button.y = point.y;
    SDL_PushEvent(&event);
}

bool positionVerificationPointer(SDL_Window* window, SDL_Point& previous, SDL_Point& expected)
{
#ifdef _WIN32
    const HWND handle = verificationHwnd(window);
    POINT pointer{};
    RECT client{};
    if (!handle || SDL_GetGlobalMouseState(nullptr, nullptr) != 0 ||
            !GetCursorPos(&pointer) || !GetClientRect(handle, &client)) return false;
    POINT target{client.right / 2, client.bottom / 2};
    if (!ClientToScreen(handle, &target) || WindowFromPoint(target) != handle) return false;
    previous = SDL_Point{static_cast<int>(pointer.x), static_cast<int>(pointer.y)};
    expected = SDL_Point{static_cast<int>(target.x), static_cast<int>(target.y)};
    return SetCursorPos(expected.x, expected.y) != FALSE;
#else
    (void)window;
    (void)previous;
    (void)expected;
    return false;
#endif
}

bool pointerIsOverVerificationWindow(SDL_Window* window)
{
#ifdef _WIN32
    const HWND handle = verificationHwnd(window);
    POINT pointer{};
    RECT client{};
    return handle && GetForegroundWindow() == handle && GetCursorPos(&pointer) && WindowFromPoint(pointer) == handle &&
            ScreenToClient(handle, &pointer) && GetClientRect(handle, &client) &&
            pointer.x >= 24 && pointer.y >= 24 && pointer.x <= client.right - 24 && pointer.y <= client.bottom - 24;
#else
    return SDL_GetMouseFocus() == window;
#endif
}
}

struct WorkbenchInputProbe::CanvasProbe {
    explicit CanvasProbe(const QByteArray& encoded)
    {
#ifdef _WIN32
        const auto json = QJsonDocument::fromJson(encoded).object();
        const int width = json.value("width").toInt();
        const int height = json.value("height").toInt();
        videoWidth = json.value("videoWidth").toInt();
        videoHeight = json.value("videoHeight").toInt();
        owner = json.value("pid").toInt();
        const int x = json.value("x").toInt();
        const int y = json.value("y").toInt();
        const auto tiles = json.value("points").toArray();
        const bool singleSource = json.value("singleSource").toBool();
        const auto interaction = json.value("interaction").toString();
        if (interaction == QStringLiteral("drag")) action = Action::Drag;
        if (interaction == QStringLiteral("hold")) action = Action::Hold;
        if (interaction == QStringLiteral("pick")) action = Action::Pick;
        if (action == Action::Drag) {
            remainingDrags = json.value("dragCount").toInt(1);
            if (singleSource || tiles.size() != 2 || remainingDrags < 1 || remainingDrags > 6) return;
        }
        if (!owner || width <= 0 || width > 8192 || height <= 0 || height > 8192 ||
            videoWidth <= 0 || videoWidth > 8192 || videoHeight <= 0 || videoHeight > 8192 ||
            (singleSource ? tiles.size() != 1 || json.contains("gap") : tiles.size() < 2 || tiles.size() > 8)) return;
        const double scale = (std::min)(double(videoWidth) / width, double(videoHeight) / height);
        const auto add = [&](const QJsonObject& point, bool gap) {
            const int px = point.value("x").toInt();
            const int py = point.value("y").toInt();
            if (px < x || py < y || qint64(px) >= qint64(x) + width || qint64(py) >= qint64(y) + height) return false;
            points.push_back({{px, py}, static_cast<short>(std::lround((videoWidth - width * scale) / 2 + (px - x) * scale)),
                               static_cast<short>(std::lround((videoHeight - height * scale) / 2 + (py - y) * scale)), gap});
            return true;
        };
        if (action == Action::Pick) {
            if (!json.contains("pick") || !json.contains("gap") || !add(json.value("gap").toObject(), true) ||
                    !add(json.value("pick").toObject(), false)) return;
        } else {
            for (const auto& tile : tiles) if (!add(tile.toObject(), false)) return;
            if (json.contains("gap") && !add(json.value("gap").toObject(), true)) return;
            if (action == Action::Drag && points.size() == 3) std::swap(points[1], points[2]);
        }
        stage = State::Waiting;
#else
        (void)encoded;
#endif
    }

    ~CanvasProbe()
    {
#ifdef _WIN32
        releaseVerificationKey();
        POINT now{};
        if (hasPointer && GetPhysicalCursorPos(&now) && now.x == last.x && now.y == last.y)
            SetPhysicalCursorPos(previous.x, previous.y);
#endif
    }

    void advance(SDL_Window* window, bool control, bool videoRendered)
    {
#ifdef _WIN32
        if (stage == State::Done) return;
        const auto now = SDL_GetTicks64();
        const auto windowPoint = [&](const Target& target) {
            SDL_Rect source{0, 0, videoWidth, videoHeight};
            SDL_Rect viewport{};
            SDL_GetWindowSize(window, &viewport.w, &viewport.h);
            StreamUtils::scaleSourceToDestinationSurface(&source, &viewport);
            return SDL_Point{viewport.x + int(std::lround(double(target.x) * viewport.w / videoWidth)),
                             viewport.y + int(std::lround(double(target.y) * viewport.h / videoHeight))};
        };
        if (action == Action::Pick) {
            if (!videoRendered || control || !verificationHwnd(window) || now < deadline) return;
            if (stage == State::Waiting) {
                stage = State::Enabling;
                deadline = now + 1400;
                return;
            }
            const auto& target = points.at(index++);
            const auto point = windowPoint(target);
            enqueueKey(window, SDL_SCANCODE_F6, true);
            enqueueKey(window, SDL_SCANCODE_F6, false);
            enqueueButton(window, point, SDL_BUTTON_LEFT, true);
            enqueueButton(window, point, SDL_BUTTON_LEFT, false);
            SDL_LogInfo(SDL_LOG_CATEGORY_APPLICATION, target.gap ? "giantsRemote tested selection in the canvas gap"
                                                               : "giantsRemote selected the secondary display in the canvas");
            if (index == points.size()) stage = State::Done;
            else deadline = now + 3500;
            return;
        }
        if (stage == State::Waiting) {
            if (!videoRendered || control || !verificationHwnd(window) || SDL_GetGlobalMouseState(nullptr, nullptr) ||
                (action == Action::Hold && (GetAsyncKeyState(VK_F13) & 0x8000)) ||
                (SDL_GetModState() & (KMOD_CTRL | KMOD_ALT | KMOD_GUI | KMOD_SHIFT)) || !GetPhysicalCursorPos(&previous)) return;
            enqueueKey(window, SDL_SCANCODE_F8, true);
            stage = State::Enabling;
            deadline = now + 300;
            return;
        }
        if (stage == State::Enabling && now < deadline) return;
        if (!control || !verificationHwnd(window)) {
            stage = State::Done;
            return;
        }
        const auto finish = [&](const char* failure) {
            if (failure) SDL_LogWarn(SDL_LOG_CATEGORY_APPLICATION, "giantsRemote canvas verification stopped: %s", failure);
            releaseVerificationKey();
            enqueueKey(window, SDL_SCANCODE_ESCAPE, true);
            stage = State::Done;
        };
        const bool routed = action != Action::Click;
        const int expectedButton = action == Action::Hold ? VK_XBUTTON2 : VK_LBUTTON;
        const auto move = [&]() {
            const auto& next = points[index];
            if (routed) {
                SDL_Event event {};
                const auto point = windowPoint(next);
                event.type = SDL_MOUSEMOTION;
                event.motion.windowID = SDL_GetWindowID(window);
                event.motion.which = verificationMouse;
                event.motion.x = point.x;
                event.motion.y = point.y;
                SDL_FlushEvent(SDL_MOUSEMOTION);
                if (SDL_PushEvent(&event) != 1) {
                    finish("motion event was not queued");
                    return;
                }
            } else if (LiSendMousePositionEvent(next.x, next.y, videoWidth, videoHeight)) {
                finish("position packet was not queued");
                return;
            }
            deadline = now + (next.gap ? 240 : 1250);
            stage = State::Moved;
        };
        if (stage == State::Enabling || stage == State::Clicked) {
            if (now < deadline) return;
            if (action == Action::Drag && hasPointer && index == 0) {
                POINT cursor{};
                if (SDL_GetGlobalMouseState(nullptr, nullptr) || !GetPhysicalCursorPos(&cursor) ||
                    cursor.x != last.x || cursor.y != last.y) {
                    finish("the pointer was moved between verification drags");
                    return;
                }
            }
            if (index < points.size()) move();
            else {
                SDL_LogInfo(SDL_LOG_CATEGORY_APPLICATION, "giantsRemote verified native canvas pointer mapping%s",
                            points.back().gap ? " and rejected gap input" : "");
                finish(nullptr);
            }
            return;
        }
        if (stage == State::Pressed || stage == State::KeyPressed || stage == State::Held) {
            const bool mouseDown = (GetAsyncKeyState(expectedButton) & 0x8000) != 0;
            if (stage == State::Held) {
                if (!mouseDown || !(GetAsyncKeyState(VK_F13) & 0x8000) || now >= deadline) finish(nullptr);
                return;
            }
            if (!mouseDown) {
                if (now >= deadline) finish("Windows did not observe the pressed mouse button");
                return;
            }
            if (stage == State::Pressed && action == Action::Hold) {
                // Use the same normalized test key as the display-switch probe.
                if (LiSendKeyboardEvent2(static_cast<short>(0x807c), KEY_ACTION_DOWN, 0, 0)) {
                    finish("the verification key packet was not queued");
                    return;
                }
                verificationKeyDown = true;
                stage = State::KeyPressed;
                deadline = now + 1200;
                return;
            }
            if (stage == State::KeyPressed) {
                if (!(GetAsyncKeyState(VK_F13) & 0x8000)) {
                    if (now >= deadline) finish("Windows observed X2 but did not observe the pressed F13");
                    return;
                }
                SDL_LogInfo(SDL_LOG_CATEGORY_APPLICATION,
                            "giantsRemote observed held X2 and F13 on the desktop canvas from %ld,%ld at %ld,%ld",
                            previous.x, previous.y, last.x, last.y);
                stage = State::Held;
                deadline = now + 12'500;
            } else {
                ++index;
                move();
            }
            return;
        }
        if (stage == State::Released) {
            if (GetAsyncKeyState(expectedButton) & 0x8000) {
                if (now >= deadline) finish("Windows did not observe the drag release");
                return;
            }
            SDL_LogInfo(SDL_LOG_CATEGORY_APPLICATION, "giantsRemote completed a cross-display drag through SDL input");
            if (--remainingDrags == 0) {
                finish(nullptr);
            } else {
                std::reverse(points.begin(), points.end());
                index = 0;
                stage = State::Clicked;
                deadline = now + 300;
            }
            return;
        }
        const auto& target = points[index];
        POINT cursor{};
        if (!GetPhysicalCursorPos(&cursor)) {
            finish("physical cursor unavailable");
            return;
        }
        if (target.gap) {
            if (cursor.x != last.x || cursor.y != last.y) {
                finish("cursor moved into or towards a desktop gap");
                return;
            }
            if (now < deadline) return;
            if (action == Action::Drag) {
                ++index;
                move();
                return;
            }
        } else if (std::abs(cursor.x - target.desktop.x) > (routed ? 8 : 3) ||
                   std::abs(cursor.y - target.desktop.y) > (routed ? 8 : 3)) {
            if (now >= deadline) finish("cursor did not reach its physical display");
            return;
        }
        DWORD windowOwner = 0;
        GetWindowThreadProcessId(WindowFromPhysicalPoint(cursor), &windowOwner);
        if (windowOwner != owner || ((!routed || index == 0) && SDL_GetGlobalMouseState(nullptr, nullptr))) {
            finish("pointer no longer lies on the fixture window");
            return;
        }
        last = cursor;
        hasPointer = true;
        if (routed) {
            const auto button = action == Action::Hold ? SDL_BUTTON_X2 : SDL_BUTTON_LEFT;
            if (index != 0 && !(GetAsyncKeyState(expectedButton) & 0x8000)) {
                finish("the drag button was released before reaching the destination");
                return;
            }
            enqueueButton(window, windowPoint(target), button, index == 0);
            stage = index == 0 ? State::Pressed : State::Released;
            deadline = now + 1200;
            return;
        }
        const int pressed = LiSendMouseButtonEvent(BUTTON_ACTION_PRESS, BUTTON_MIDDLE);
        const int released = LiSendMouseButtonEvent(BUTTON_ACTION_RELEASE, BUTTON_MIDDLE);
        if (pressed || released) {
            finish("mouse button packet was not queued");
            return;
        }
        ++index;
        stage = State::Clicked;
        deadline = now + 180;
#else
        (void)window;
        (void)control;
        (void)videoRendered;
#endif
    }

    bool active() const { return stage != State::Waiting && stage != State::Done; }
    bool consumeEcho(const SDL_Event& event) const
    {
        if (!active()) return false;
        if (event.type == SDL_MOUSEMOTION) return event.motion.which != verificationMouse;
        if (action == Action::Click) return false;
        if (event.type == SDL_MOUSEBUTTONDOWN || event.type == SDL_MOUSEBUTTONUP)
            return event.button.which != verificationMouse;
        if (action == Action::Hold && (event.type == SDL_KEYDOWN || event.type == SDL_KEYUP))
            return event.key.keysym.scancode == SDL_SCANCODE_F13 && event.key.padding2 != verificationKey;
        return false;
    }

private:
    enum class State { Waiting, Enabling, Moved, Clicked, Pressed, KeyPressed, Held, Released, Done };
    enum class Action { Click, Drag, Hold, Pick };
    State stage = State::Done;
    Action action = Action::Click;
#ifdef _WIN32
    struct Target { POINT desktop; short x; short y; bool gap; };
    void releaseVerificationKey()
    {
        if (!verificationKeyDown) return;
        LiSendKeyboardEvent2(static_cast<short>(0x807c), KEY_ACTION_UP, 0, 0);
        verificationKeyDown = false;
    }

    std::vector<Target> points;
    size_t index = 0;
    int videoWidth = 0;
    int videoHeight = 0;
    int remainingDrags = 1;
    DWORD owner = 0;
    Uint64 deadline = 0;
    bool hasPointer = false;
    bool verificationKeyDown = false;
    POINT previous{};
    POINT last{};
#endif
};

WorkbenchInputProbe::WorkbenchInputProbe(bool enabled)
    : m_Stage(Stage::Finished)
{
    if (!enabled) return;
    const auto directory = qEnvironmentVariable("JRC_WORKBENCH_VERIFY_PRIVACY_DIR");
    if (!directory.isEmpty()) {
        const QDir fixture(directory);
        if (fixture.dirName().startsWith(QStringLiteral("JavaRemote-workbench-qa-"))) {
            m_PrivacyDirectory = directory;
            while (fixture.exists(QStringLiteral("privacy-key-%1.sent").arg(m_PrivacyRequest))) ++m_PrivacyRequest;
        }
        return;
    }
    static bool attempted = false;
    if (!attempted) {
        attempted = true;
        m_HoldForDisplaySwitch = qEnvironmentVariableIsSet("JRC_WORKBENCH_VERIFY_SWITCH_KEY");
        const auto canvas = qgetenv("JRC_WORKBENCH_VERIFY_CANVAS");
        if (canvas.isEmpty()) m_Stage = Stage::Waiting;
        else m_Canvas = std::make_unique<CanvasProbe>(canvas);
    }
}

WorkbenchInputProbe::~WorkbenchInputProbe()
{
    if (m_SwitchKeySent) LiSendKeyboardEvent2(static_cast<short>(0x807c), KEY_ACTION_UP, 0, 0);
    restorePointer();
}

void WorkbenchInputProbe::restorePointer()
{
#ifdef _WIN32
    POINT current{};
    if (m_PointerPositioned && GetCursorPos(&current) &&
            current.x == m_VerificationPointer.x && current.y == m_VerificationPointer.y) {
        SetCursorPos(m_PreviousPointer.x, m_PreviousPointer.y);
    }
    m_PointerPositioned = false;
#endif
}

void WorkbenchInputProbe::advance(SDL_Window* window, bool control, bool videoRendered)
{
#ifdef _WIN32
    if (m_HoldForDisplaySwitch) {
        if (m_Stage==Stage::Finished) return;
        auto now=SDL_GetTicks64();
        if (!m_SwitchKeySent) {
            if (!videoRendered || !verificationHwnd(window) || (GetAsyncKeyState(VK_F13)&0x8000) ||
                (SDL_GetModState() & (KMOD_CTRL|KMOD_ALT|KMOD_GUI|KMOD_SHIFT))) return;
            if (LiSendKeyboardEvent2(static_cast<short>(0x807c), KEY_ACTION_DOWN, 0, 0)==0) {
                m_SwitchKeySent=true;
                m_Deadline=now+12500;
            }
        } else if (now>=m_Deadline) {
            LiSendKeyboardEvent2(static_cast<short>(0x807c), KEY_ACTION_UP, 0, 0);
            m_SwitchKeySent=false;
            m_Stage=Stage::Finished;
        } else if (!m_KeyDown && (GetAsyncKeyState(VK_F13)&0x8000)) {
            m_KeyDown=true;
            SDL_LogInfo(SDL_LOG_CATEGORY_APPLICATION,"giantsRemote observed a held F13 before switching displays");
        }
        return;
    }
#endif
    if (!m_PrivacyDirectory.isEmpty()) {
        if (!videoRendered || SDL_GetKeyboardFocus() != window || !(LiGetHostFeatureFlags() & 0x40000000u)) return;
        const QDir directory(m_PrivacyDirectory);
        const auto name=QStringLiteral("privacy-key-%1").arg(m_PrivacyRequest);
        const bool on=directory.exists(name + QStringLiteral("-on"));
        if (!on && !directory.exists(name + QStringLiteral("-off"))) return;
        enqueueKey(window, SDL_SCANCODE_F7, true, on ? KMOD_NONE : KMOD_SHIFT);
        enqueueKey(window, SDL_SCANCODE_F7, false, on ? KMOD_NONE : KMOD_SHIFT);
        QFile ack(directory.filePath(name + QStringLiteral(".sent")));
        if (ack.open(QIODevice::WriteOnly)) {
            ack.close();
            ++m_PrivacyRequest;
        }
        return;
    }
    if (m_Canvas) {
        m_Canvas->advance(window, control, videoRendered);
        return;
    }
    const Uint64 now = SDL_GetTicks64();
    const bool focused = SDL_GetKeyboardFocus() == window;
    switch (m_Stage) {
    case Stage::Waiting:
        // Use only the verification viewer, once it owns focus.
        if (videoRendered && focused && !control && !(SDL_GetModState() & (KMOD_CTRL | KMOD_ALT | KMOD_GUI | KMOD_SHIFT))) {
            m_Stage = Stage::Enabling;
            m_Deadline = now + 150;
            enqueueKey(window, SDL_SCANCODE_F8, true);
        }
        break;
    case Stage::Enabling:
        if (now < m_Deadline) break;
        if (control && focused && !pointerIsOverVerificationWindow(window)) {
            m_PointerPositioned = positionVerificationPointer(window, m_PreviousPointer, m_VerificationPointer);
        }
        m_Stage = Stage::ConfirmingPointer;
        m_Deadline = now + 180;
        break;
    case Stage::ConfirmingPointer:
        if (now < m_Deadline) break;
        if (!control || !focused) {
            m_Stage = Stage::Finished;
            break;
        }
        {
            int width, height;
            SDL_GetWindowSize(window, &width, &height);
            m_MouseSent = SDL_GetGlobalMouseState(nullptr, nullptr) == 0 && pointerIsOverVerificationWindow(window);
            enqueueKey(window, SDL_SCANCODE_F13, true);
            enqueueKey(window, SDL_SCANCODE_F13, false);
            if (m_MouseSent) {
                SDL_LogInfo(SDL_LOG_CATEGORY_APPLICATION, "giantsRemote testing the middle button inside its own verification window");
                enqueueButton(window, {width / 2, height / 2}, SDL_BUTTON_MIDDLE, true);
                enqueueButton(window, {width / 2, height / 2}, SDL_BUTTON_MIDDLE, false);
            } else {
                SDL_LogInfo(SDL_LOG_CATEGORY_APPLICATION, "giantsRemote skipped mouse input because the pointer could not be confined to its verification window");
            }
        }
        m_Stage = Stage::AwaitingEcho;
        m_Deadline = now + 1600;
        break;
    case Stage::AwaitingEcho:
        if (!control || !focused || now >= m_Deadline || (m_KeyDown && m_KeyUp && (!m_MouseSent || (m_MouseDown && m_MouseUp)))) {
            if (control) enqueueKey(window, SDL_SCANCODE_ESCAPE, true);
            m_Stage = Stage::Releasing;
        }
        break;
    case Stage::Releasing:
        if (control) break;
        restorePointer();
        if (m_KeyDown && m_KeyUp) SDL_LogInfo(SDL_LOG_CATEGORY_APPLICATION, "giantsRemote verified loopback keyboard down/up and released input");
        if (m_MouseDown && m_MouseUp) SDL_LogInfo(SDL_LOG_CATEGORY_APPLICATION, "giantsRemote verified loopback mouse down/up and released input");
        m_Stage = Stage::Finished;
        break;
    case Stage::Finished:
        break;
    }
}

bool WorkbenchInputProbe::consumeEcho(SDL_Window* window, const SDL_Event& event)
{
    if (m_HoldForDisplaySwitch) return m_SwitchKeySent &&
            (event.type==SDL_KEYDOWN||event.type==SDL_KEYUP) && event.key.keysym.scancode==SDL_SCANCODE_F13;
    // On one desktop the host's pointer moves return to the viewer as local motion.
    if (m_Canvas) return m_Canvas->consumeEcho(event);
    if (event.type == SDL_MOUSEMOTION && m_Stage != Stage::Waiting && m_Stage != Stage::Finished) return true;
    if (m_Stage != Stage::AwaitingEcho && m_Stage != Stage::Releasing) return false;
    const Uint32 windowId = SDL_GetWindowID(window);
    if ((event.type == SDL_KEYDOWN || event.type == SDL_KEYUP) && event.key.windowID == windowId &&
        event.key.keysym.scancode == SDL_SCANCODE_F13 && event.key.padding2 != verificationKey) {
        if (event.type == SDL_KEYDOWN) m_KeyDown = true;
        else m_KeyUp = true;
        return true;
    }
    if (m_MouseSent && (event.type == SDL_MOUSEBUTTONDOWN || event.type == SDL_MOUSEBUTTONUP) &&
        event.button.windowID == windowId && event.button.button == SDL_BUTTON_MIDDLE && event.button.which != verificationMouse) {
        if (event.type == SDL_MOUSEBUTTONDOWN) m_MouseDown = true;
        else m_MouseUp = true;
        return true;
    }
    return false;
}
