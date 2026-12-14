#pragma once
#include "RemoteSession.hpp"
#include "PeerServices.hpp"
#include "TransferBridge.hpp"
#include <QQuickItem>
#include <QQuickWindow>
#include <QVideoSink>
#include <QPointer>
#include <QKeyEvent>
#include <QMouseEvent>
#include <QWheelEvent>
#include <QFocusEvent>
#include <QtCore/qt_windows.h>

class RemoteVideoItem:public QQuickItem {
    Q_OBJECT
    Q_PROPERTY(RemoteSession* session READ session WRITE setSession NOTIFY changed)
    Q_PROPERTY(PeerServices* clipboardPeer READ clipboardPeer WRITE setClipboardPeer NOTIFY changed)
    Q_PROPERTY(QVideoSink* videoSink READ videoSink WRITE setVideoSink NOTIFY changed)
    Q_PROPERTY(QRectF region READ region WRITE setRegion NOTIFY changed)
    Q_PROPERTY(QSizeF canvasSize READ canvasSize WRITE setCanvasSize NOTIFY changed)
    Q_PROPERTY(QRectF contentRect READ contentRect WRITE setContentRect NOTIFY contentRectChanged)
    Q_PROPERTY(bool routeSystemKeys READ routeSystemKeys WRITE setRouteSystemKeys NOTIFY routeChanged)
    Q_PROPERTY(bool controlling READ controlling WRITE setControlling NOTIFY changed)
    Q_PROPERTY(QRect sourceCrop READ sourceCrop NOTIFY frameGeometryChanged)
    Q_PROPERTY(QRect videoRect READ videoRect NOTIFY frameGeometryChanged)
    Q_PROPERTY(QSize frameSize READ frameSize NOTIFY frameGeometryChanged)
public:
    explicit RemoteVideoItem(QQuickItem* parent=nullptr):QQuickItem(parent){
        connect(this,&QQuickItem::windowChanged,this,[this](QQuickWindow* next){
            if (trackedWindow) trackedWindow->removeEventFilter(this);
            trackedWindow=next;
            if (next) next->installEventFilter(this);
        });
        trackedWindow=window();
        if (trackedWindow) trackedWindow->installEventFilter(this);
        setAcceptedMouseButtons(Qt::AllButtons);setAcceptHoverEvents(true);setActiveFocusOnTab(true);
    }
    ~RemoteVideoItem()override{setRouteSystemKeys(false);release();}
    bool routeSystemKeys() const { return systemHook != nullptr; }
    void setRouteSystemKeys(bool enable) {
        if(enable == routeSystemKeys()) return;
        if(enable) {
            if(!window()) return;
            if(activeView && activeView!=this) activeView->setRouteSystemKeys(false);
            targetWindow = reinterpret_cast<HWND>(window()->winId());
            systemHook = SetWindowsHookExW(WH_KEYBOARD_LL, systemKey, GetModuleHandleW(nullptr), 0);
            if(systemHook) activeView=this;
        } else {
            if(activeView==this) activeView=nullptr;
            UnhookWindowsHookEx(systemHook);
            systemHook=nullptr;
            if(heldSystem) release();
        }
        emit routeChanged();
    }
#ifdef JRC_WORKBENCH_VERIFICATION
    Q_INVOKABLE bool verifySystemKey(int code,bool down){return routeSystemKeys() && relaySystemKey(code,down);}
#endif
    PeerServices* clipboardPeer() const { return peer; }
    void setClipboardPeer(PeerServices* value) {
        if (peer == value) return;
        cancelPendingPaste();
        if (peer) disconnect(peer,nullptr,this,nullptr);
        peer = value;
        waitingPaste = false;
        if (peer) {
            connect(peer,&PeerServices::cancelPaste,this,[this]{
                waitingPaste=false;
            });
            connect(peer,&PeerServices::clipboardCommitted,this,[this](quint32 sequence){
                if (!waitingPaste || sequence != pasteRevision) return;
                waitingPaste = false;
                if (ready() && hasActiveFocus()) {
                    if (pasteClock.elapsed()<120000) owner->sendInput(WorkbenchChannel::Paste);
                }
            });
        }
        emit changed();
    }
    RemoteSession* session()const{return owner;}
    void setSession(RemoteSession* value){
        if(owner==value)return;release();if(owner)disconnect(owner->frames(),nullptr,this,nullptr);
        owner=value;if(owner)connect(owner->frames(),&FrameSource::frameReady,this,&RemoteVideoItem::updateFrame);
        updateFrame();emit changed();
    }
    QVideoSink* videoSink()const{return sink;}
    void setVideoSink(QVideoSink* value){if(sink==value)return;sink=value;updateFrame();emit changed();}
    QRectF region()const{return area;}
    void setRegion(QRectF value){if(area==value)return;release();area=value;updateFrame();emit changed();}
    QSizeF canvasSize()const{return canvas;}
    void setCanvasSize(QSizeF value){if(canvas==value)return;canvas=value;updateFrame();emit changed();}
    QRectF contentRect()const{return content;}
    void setContentRect(QRectF value){if(content==value)return;content=value;emit contentRectChanged();}
    bool controlling()const{return control;}
    QRect sourceCrop()const{return cropPixels;}
    QRect videoRect()const{return sinkRect;}
    QSize frameSize()const{return pixels;}
    void setControlling(bool value){if(control==value)return;if(!value)release();control=value;emit changed();}
    void cancelPendingPaste(){
        if(waitingPaste && peer)peer->cancelRequest(pasteRevision);
        waitingPaste=false;
    }
    Q_INVOKABLE void release(){heldSystem=0;cancelPendingPaste();if(owner&&ownsInput)owner->sendInput(WorkbenchChannel::ReleaseInput);ownsInput=false;}
signals:
    void routeChanged();
    void changed();
    void frameGeometryChanged();
    void contentRectChanged();
    void toggleControlRequested();
    void closeRequested();
    void copyRequested();
    void pasteFilesRequested();
    void privacyRequested(bool enabled);
protected:
    void focusOutEvent(QFocusEvent* event)override{release();QQuickItem::focusOutEvent(event);}
    bool event(QEvent* event)override{
        // Accept the override before Qt's shortcut map can consume the press.
        // Text fields, the transfer window and watch-only views keep their own shortcuts.
        if(event->type()==QEvent::ShortcutOverride && ready() && hasActiveFocus() && !heldSystem){
            auto* k=static_cast<QKeyEvent*>(event);
            if(k->modifiers()==Qt::ControlModifier &&
               (k->key()==Qt::Key_C || k->key()==Qt::Key_X || k->key()==Qt::Key_V || k->key()==Qt::Key_Insert)){
                k->accept();
                return true;
            }
        }
        // Tab and Backtab normally move Qt Quick focus before keyPressEvent.
        if((event->type()==QEvent::KeyPress||event->type()==QEvent::KeyRelease) && ready() && hasActiveFocus()){
            auto* k=static_cast<QKeyEvent*>(event);
            if(k->key()==Qt::Key_Tab || k->key()==Qt::Key_Backtab){
                key(k,event->type()==QEvent::KeyPress);
                return true;
            }
        }
        return QQuickItem::event(event);
    }
    void keyPressEvent(QKeyEvent* event)override{key(event,true);}
    void keyReleaseEvent(QKeyEvent* event)override{key(event,false);}
    void hoverMoveEvent(QHoverEvent* event)override{if(hasActiveFocus())position(event->position(),false);}
    bool eventFilter(QObject* watched,QEvent* event) override {
        // Detached monitors share one desktop and keyboard. Use the actual mouse
        // event on the hovered monitor, never a synthetic Quick hover on a redraw.
        // Keep the foreground window and native text focus intact.
        if (event->type()==QEvent::MouseMove && watched==window() && !window()->isActive() &&
                control && isVisible() && isEnabled() && !window()->property("controlsVisible").toBool()) {
            auto* from=qobject_cast<RemoteVideoItem*>(QGuiApplication::focusObject());
            auto* move=static_cast<QMouseEvent*>(event);
            if (from && from!=this && from->owner==owner && from->ready() && from->hasActiveFocus()
                    && move->buttons()==Qt::NoButton) {
                const auto point=mapFromScene(move->position());
                if (content.contains(point)) {
                    from->cancelPendingPaste();
                    from->ownsInput=true;
                    sendPosition(point);
                }
            }
        }
        return QQuickItem::eventFilter(watched,event);
    }
    void mouseMoveEvent(QMouseEvent* event)override{event->setAccepted(position(event->position(),ownsInput));}
    void mousePressEvent(QMouseEvent* event)override{
        cancelPendingPaste();forceActiveFocus(Qt::MouseFocusReason);if(!position(event->position(),false)){event->ignore();return;}
        const auto button=mapButton(event->button());if(button){ownsInput=true;owner->sendInput(WorkbenchChannel::Button,button,1);}event->accept();
    }
    void mouseReleaseEvent(QMouseEvent* event)override{
        if(!ready()){event->ignore();return;}position(event->position(),true);
        const auto button=mapButton(event->button());if(button)owner->sendInput(WorkbenchChannel::Button,button,0);event->accept();
    }
    void wheelEvent(QWheelEvent* event)override{
        if(!hasActiveFocus()||!position(event->position(),false)){event->ignore();return;}
        const auto delta=event->angleDelta();owner->sendInput(WorkbenchChannel::Wheel,qBound(-32767,delta.y(),32767),qBound(-32767,delta.x(),32767));event->accept();
    }
private:
    // Windows consumes shell shortcuts before Qt can dispatch them. Only
    // route shell modifiers, Print Screen and Ctrl+Esc here. Text and all
    // other keys continue through Qt's normal focused-window dispatch.
    inline static thread_local RemoteVideoItem* activeView=nullptr;
    HWND targetWindow=nullptr;
    HHOOK systemHook=nullptr;
    unsigned heldSystem=0;
    static LRESULT CALLBACK systemKey(int action,WPARAM message,LPARAM data) {
        auto* view=activeView;
        if(action==HC_ACTION && view && GetForegroundWindow()==view->targetWindow && GetFocus()==view->targetWindow) {
            auto* event=reinterpret_cast<const KBDLLHOOKSTRUCT*>(data);
            if(!(event->flags&LLKHF_INJECTED)
               && view->relaySystemKey(event->vkCode,!(event->flags&LLKHF_UP))) return 1;
        }
        return CallNextHookEx(nullptr,action,message,data);
    }
    enum Held : unsigned { LeftWin=1,RightWin=2,LeftAlt=4,RightAlt=8,Print=16,CtrlEsc=32 };
    int shellFlags() const {
        return ((heldSystem&(LeftWin|RightWin))?8:0)|((heldSystem&(LeftAlt|RightAlt))?4:0);
    }
    bool relaySystemKey(int code,bool down) {
        unsigned bit;
        switch(code) {
        case VK_LWIN: bit=LeftWin;break;
        case VK_RWIN: bit=RightWin;break;
        case VK_LMENU: bit=LeftAlt;break;
        case VK_RMENU:
            // Windows represents AltGr as Ctrl + right Alt. Preserve text input.
            if(down && !(heldSystem&RightAlt) && (GetAsyncKeyState(VK_CONTROL)&0x8000)) return false;
            bit=RightAlt;break;
        case VK_SNAPSHOT: bit=Print;break;
        case VK_ESCAPE:
            if(!(heldSystem&CtrlEsc) && !(GetAsyncKeyState(VK_CONTROL)&0x8000))return false;
            bit=CtrlEsc;break;
        default: return false;
        }
        if(!ready()||!hasActiveFocus())return false;
        if(bool(heldSystem&bit)==down)return down;
        heldSystem=down?(heldSystem|bit):(heldSystem&~bit);
        cancelPendingPaste();
        ownsInput=true;
        const int extended=(bit==LeftAlt||bit==CtrlEsc)?0:16;
        // The low-level Esc event can arrive before Qt dispatches Ctrl/Shift.
        const int chord=bit==CtrlEsc && down ? (2 | ((GetAsyncKeyState(VK_SHIFT)&0x8000)?1:0)) : 0;
        owner->sendInput(WorkbenchChannel::Key,code,down?1:0,extended|shellFlags()|chord);
        return true;
    }
    bool ready()const{return control&&window()&&window()->isActive()&&owner&&owner->mayControl()&&owner->frames()->available();}
    void updateFrame(){
        const auto nextCrop=owner?owner->frames()->crop(area,canvas):QRect{};
        const auto nextSize=owner?owner->frames()->frameSize():QSize{};
        const auto next=owner&&sink?owner->frames()->frameForOutput(nextCrop):QVideoFrame{};
        // Keep absolute coordinates for pointer input and network statistics.
        // Only VideoOutput sees the local, zero-based cropped buffer.
        const auto nextRect=next.isValid() && next.size()!=nextCrop.size()
            ? QRect(-nextCrop.topLeft(),next.size()) : QRect(QPoint(),nextCrop.size());
        if(nextCrop!=cropPixels||nextSize!=pixels||nextRect!=sinkRect){
            cropPixels=nextCrop;pixels=nextSize;sinkRect=nextRect;emit frameGeometryChanged();
        }
        if(sink&&(next.isValid()||sink->videoFrame().isValid()))sink->setVideoFrame(next);
    }
    bool position(QPointF point,bool clamp){
        if(!ready()||content.isEmpty()||(!clamp&&!content.contains(point)))return false;
        ownsInput=true;
        return sendPosition(point);
    }
    bool sendPosition(QPointF point){
        const auto crop=owner->frames()->crop(area,canvas);const auto size=owner->frames()->referenceSize();const auto origin=owner->frames()->referenceOrigin();
        if(crop.isEmpty()||size.isEmpty()||size.width()>32767||size.height()>32767)return false;
        const int x=qBound(0,int(crop.x()-origin.x()+(point.x()-content.x())*crop.width()/content.width()),size.width()-1);
        const int y=qBound(0,int(crop.y()-origin.y()+(point.y()-content.y())*crop.height()/content.height()),size.height()-1);
        owner->sendInput(WorkbenchChannel::Pointer,x,y,size.width(),size.height());return true;
    }
    void key(QKeyEvent* event,bool down){
        if (down && !event->isAutoRepeat()) cancelPendingPaste();
        if(event->key()==Qt::Key_Meta||event->key()==Qt::Key_Super_L||event->key()==Qt::Key_Super_R){
            event->setAccepted(routeSystemKeys() && relaySystemKey(event->nativeVirtualKey()==VK_RWIN || event->key()==Qt::Key_Super_R ? VK_RWIN : VK_LWIN,down));
            return;
        }
        const auto effectiveMods=event->modifiers() | ((shellFlags()&4)?Qt::AltModifier:Qt::NoModifier)
                                  | ((shellFlags()&8)?Qt::MetaModifier:Qt::NoModifier);
        if(event->key()==Qt::Key_F7){if(ready()&&down&&!event->isAutoRepeat())emit privacyRequested(!(event->modifiers()&Qt::ShiftModifier));event->accept();return;}
        if(event->key()==Qt::Key_F8){if(down&&!event->isAutoRepeat())emit toggleControlRequested();event->accept();return;}
        if(down&&event->key()==Qt::Key_Q&&(effectiveMods&(Qt::ControlModifier|Qt::AltModifier|Qt::ShiftModifier))==(Qt::ControlModifier|Qt::AltModifier|Qt::ShiftModifier)){
            release();emit closeRequested();event->accept();return;
        }
        // Consume both halves of a file paste even when Ctrl is released first.
        // A held V must never enqueue additional copies or paste stale remote text.
        if(event->key()==Qt::Key_V && consumedPaste && (!down || event->isAutoRepeat())){
            if(!event->isAutoRepeat())consumedPaste=false;
            event->accept();return;
        }
        if(!ready()){event->ignore();return;}
        if(down && !event->isAutoRepeat() && event->key()==Qt::Key_V) consumedPaste=false;
        if(!heldSystem && down && !event->isAutoRepeat() && event->key()==Qt::Key_V && !(peer && peer->preferRemotePaste())){
            consumedPaste=event->modifiers()==Qt::ControlModifier && TransferBridge::hasFileClipboard();
            if(consumedPaste){event->accept();emit pasteFilesRequested();return;}
            if (event->modifiers()==Qt::ControlModifier && peer) {
                const auto decision=peer->preparePaste(pasteRevision);
                if (decision!=PasteGuard::Action::Forward) {
                    consumedPaste = true;
                    waitingPaste = true;
                    pasteClock.start();
                    event->accept();
                    return;
                }
            }
        }
        int code=int(event->nativeVirtualKey());
        if(!code){
            const int key=event->key();if((key>=Qt::Key_A&&key<=Qt::Key_Z)||(key>=Qt::Key_0&&key<=Qt::Key_9))code=key;
            else if(key>=Qt::Key_F1&&key<=Qt::Key_F24)code=0x70+key-Qt::Key_F1;
            else switch(key){case Qt::Key_Control:code=0x11;break;case Qt::Key_Shift:code=0x10;break;case Qt::Key_Alt:code=0x12;break;
            case Qt::Key_Return:case Qt::Key_Enter:code=0x0d;break;case Qt::Key_Escape:code=0x1b;break;case Qt::Key_Tab:case Qt::Key_Backtab:code=9;break;
            case Qt::Key_Backspace:code=8;break;case Qt::Key_Space:code=0x20;break;case Qt::Key_Delete:code=0x2e;break;case Qt::Key_Insert:code=0x2d;break;
            case Qt::Key_Left:code=0x25;break;case Qt::Key_Up:code=0x26;break;case Qt::Key_Right:code=0x27;break;case Qt::Key_Down:code=0x28;break;default:break;}
        }
        if(code<1||code>255){event->ignore();return;}
        const auto mods=effectiveMods;int flags=(mods&Qt::ShiftModifier?1:0)|(mods&Qt::ControlModifier?2:0)|(mods&Qt::AltModifier?4:0)|(shellFlags()&8);
        if((event->nativeScanCode()&0x100)||event->key()==Qt::Key_Enter||(code>=0x21&&code<=0x2e))flags|=16;
        // Windows autorepeat releases are synthetic; keep the physical key down until its final release.
        if(!down&&event->isAutoRepeat()){event->accept();return;}
        const bool copy = !heldSystem && down && !event->isAutoRepeat() && mods==Qt::ControlModifier &&
                (code==0x43 || code==0x58 || code==0x2d);
        if (peer && copy) peer->noteRemoteCopy();
        ownsInput=true;owner->sendInput(WorkbenchChannel::Key,code,down?1:0,flags);
        if (copy && code!=0x58) emit copyRequested();
        else if (copy && peer) peer->syncSoon();
        event->accept();
    }
    static int mapButton(Qt::MouseButton value){switch(value){case Qt::LeftButton:return 1;case Qt::MiddleButton:return 2;case Qt::RightButton:return 3;case Qt::BackButton:return 4;case Qt::ForwardButton:return 5;default:return 0;}}
    QPointer<QQuickWindow> trackedWindow;
    QPointer<RemoteSession> owner;
    QPointer<PeerServices> peer;
    QElapsedTimer pasteClock;
    quint32 pasteRevision = 0;
    bool waitingPaste = false;
    QPointer<QVideoSink> sink;
    QRectF area{0,0,1,1},content;
    QSizeF canvas;
    QRect cropPixels,sinkRect;
    QSize pixels;
    bool control=true,ownsInput=false,consumedPaste=false;
};
