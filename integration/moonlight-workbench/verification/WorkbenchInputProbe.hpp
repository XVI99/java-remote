#pragma once

#include <SDL.h>
#include <QString>
#include <memory>

class WorkbenchInputProbe {
public:
    explicit WorkbenchInputProbe(bool enabled);
    ~WorkbenchInputProbe();
    void advance(SDL_Window* window, bool control, bool videoRendered);
    bool consumeEcho(SDL_Window* window, const SDL_Event& event);

private:
    struct CanvasProbe;
    std::unique_ptr<CanvasProbe> m_Canvas;
    QString m_PrivacyDirectory;
    int m_PrivacyRequest = 1;
    bool m_HoldForDisplaySwitch = false;
    bool m_SwitchKeySent = false;
    void restorePointer();
    enum class Stage { Waiting, Enabling, ConfirmingPointer, AwaitingEcho, Releasing, Finished };
    Stage m_Stage;
    Uint64 m_Deadline = 0;
    bool m_KeyDown = false;
    bool m_KeyUp = false;
    bool m_MouseSent = false;
    bool m_MouseDown = false;
    bool m_MouseUp = false;
    bool m_PointerPositioned = false;
    SDL_Point m_PreviousPointer{};
    SDL_Point m_VerificationPointer{};
};
