#pragma once
#include "RemoteSession.hpp"
#include "TransferBridge.hpp"
#include <QQuickItem>
#include <QQuickWindow>
#include <QVideoSink>
#include <QPointer>
#include <QKeyEvent>
#include <QMouseEvent>
#include <QWheelEvent>
#include <QFocusEvent>

class RemoteVideoItem:public QQuickItem {
    Q_OBJECT
    Q_PROPERTY(RemoteSession* session READ session WRITE setSession NOTIFY changed)
    Q_PROPERTY(QVideoSink* videoSink READ videoSink WRITE setVideoSink NOTIFY changed)
    Q_PROPERTY(QRectF region READ region WRITE setRegion NOTIFY changed)
    Q_PROPERTY(QSizeF canvasSize READ canvasSize WRITE setCanvasSize NOTIFY changed)
    Q_PROPERTY(QRectF contentRect READ contentRect WRITE setContentRect NOTIFY contentRectChanged)
    Q_PROPERTY(bool controlling READ controlling WRITE setControlling NOTIFY changed)
    Q_PROPERTY(QRect sourceCrop READ sourceCrop NOTIFY frameGeometryChanged)
    Q_PROPERTY(QRect videoRect READ videoRect NOTIFY frameGeometryChanged)
    Q_PROPERTY(QSize frameSize READ frameSize NOTIFY frameGeometryChanged)
public:
    explicit RemoteVideoItem(QQuickItem* parent=nullptr):QQuickItem(parent){
        setAcceptedMouseButtons(Qt::AllButtons);setAcceptHoverEvents(true);setActiveFocusOnTab(true);
    }
    ~RemoteVideoItem()override{release();}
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
    Q_INVOKABLE void release(){if(owner&&ownsInput)owner->sendInput(WorkbenchChannel::ReleaseInput);ownsInput=false;}
signals:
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
    void keyPressEvent(QKeyEvent* event)override{key(event,true);}
    void keyReleaseEvent(QKeyEvent* event)override{key(event,false);}
    void hoverMoveEvent(QHoverEvent* event)override{if(hasActiveFocus())position(event->position(),false);}
    void mouseMoveEvent(QMouseEvent* event)override{event->setAccepted(position(event->position(),ownsInput));}
    void mousePressEvent(QMouseEvent* event)override{
        forceActiveFocus(Qt::MouseFocusReason);if(!position(event->position(),false)){event->ignore();return;}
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
    bool ready()const{return control&&window()&&window()->isActive()&&owner&&owner->connected()&&owner->frames()->available();}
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
        const auto crop=owner->frames()->crop(area,canvas);const auto size=owner->frames()->referenceSize();const auto origin=owner->frames()->referenceOrigin();
        if(crop.isEmpty()||size.isEmpty()||size.width()>32767||size.height()>32767)return false;
        const int x=qBound(0,int(crop.x()-origin.x()+(point.x()-content.x())*crop.width()/content.width()),size.width()-1);
        const int y=qBound(0,int(crop.y()-origin.y()+(point.y()-content.y())*crop.height()/content.height()),size.height()-1);
        ownsInput=true;owner->sendInput(WorkbenchChannel::Pointer,x,y,size.width(),size.height());return true;
    }
    void key(QKeyEvent* event,bool down){
        if(event->key()==Qt::Key_F7){if(ready()&&down&&!event->isAutoRepeat())emit privacyRequested(!(event->modifiers()&Qt::ShiftModifier));event->accept();return;}
        if(event->key()==Qt::Key_F8){if(down&&!event->isAutoRepeat())emit toggleControlRequested();event->accept();return;}
        if(down&&event->key()==Qt::Key_Q&&(event->modifiers()&(Qt::ControlModifier|Qt::AltModifier|Qt::ShiftModifier))==(Qt::ControlModifier|Qt::AltModifier|Qt::ShiftModifier)){
            release();emit closeRequested();event->accept();return;
        }
        // Consume both halves of a file paste even when Ctrl is released first.
        // A held V must never enqueue additional copies or paste stale remote text.
        if(event->key()==Qt::Key_V && pastedFiles && (!down || event->isAutoRepeat())){
            if(!event->isAutoRepeat())pastedFiles=false;
            event->accept();return;
        }
        if(!ready()){event->ignore();return;}
        if(down && !event->isAutoRepeat() && event->key()==Qt::Key_V){
            pastedFiles=event->modifiers()==Qt::ControlModifier && TransferBridge::hasFileClipboard();
            if(pastedFiles){event->accept();emit pasteFilesRequested();return;}
        }
        int code=int(event->nativeVirtualKey());
        if(!code){
            const int key=event->key();if((key>=Qt::Key_A&&key<=Qt::Key_Z)||(key>=Qt::Key_0&&key<=Qt::Key_9))code=key;
            else if(key>=Qt::Key_F1&&key<=Qt::Key_F24)code=0x70+key-Qt::Key_F1;
            else switch(key){case Qt::Key_Control:code=0x11;break;case Qt::Key_Shift:code=0x10;break;case Qt::Key_Alt:code=0x12;break;
            case Qt::Key_Return:case Qt::Key_Enter:code=0x0d;break;case Qt::Key_Escape:code=0x1b;break;case Qt::Key_Tab:code=9;break;
            case Qt::Key_Backspace:code=8;break;case Qt::Key_Space:code=0x20;break;case Qt::Key_Delete:code=0x2e;break;
            case Qt::Key_Left:code=0x25;break;case Qt::Key_Up:code=0x26;break;case Qt::Key_Right:code=0x27;break;case Qt::Key_Down:code=0x28;break;default:break;}
        }
        if(code<1||code>255){event->ignore();return;}
        const auto mods=event->modifiers();int flags=(mods&Qt::ShiftModifier?1:0)|(mods&Qt::ControlModifier?2:0)|(mods&Qt::AltModifier?4:0)|(mods&Qt::MetaModifier?8:0);
        if((event->nativeScanCode()&0x100)||event->key()==Qt::Key_Enter||(code>=0x21&&code<=0x2e))flags|=16;
        // Windows autorepeat releases are synthetic; keep the physical key down until its final release.
        if(!down&&event->isAutoRepeat()){event->accept();return;}
        ownsInput=true;owner->sendInput(WorkbenchChannel::Key,code,down?1:0,flags);
        if(!down&&(code==0x43||code==0x2d)&&(flags&2))emit copyRequested();
        event->accept();
    }
    static int mapButton(Qt::MouseButton value){switch(value){case Qt::LeftButton:return 1;case Qt::MiddleButton:return 2;case Qt::RightButton:return 3;case Qt::BackButton:return 4;case Qt::ForwardButton:return 5;default:return 0;}}
    QPointer<RemoteSession> owner;
    QPointer<QVideoSink> sink;
    QRectF area{0,0,1,1},content;
    QSizeF canvas;
    QRect cropPixels,sinkRect;
    QSize pixels;
    bool control=true,ownsInput=false,pastedFiles=false;
};
