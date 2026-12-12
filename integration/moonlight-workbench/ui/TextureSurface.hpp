#pragma once
#include "FrameSource.hpp"
#include <QPointer>
#include <QQuickItem>

// The GUI thread keeps just the newest slot lease. updatePaintNode runs while
// Qt has blocked the GUI thread, so the render thread never sees a torn lease.
class TextureSurface : public QQuickItem {
    Q_OBJECT
    Q_PROPERTY(FrameSource* source READ source WRITE setSource NOTIFY sourceChanged)
    Q_PROPERTY(QRect sourceCrop READ sourceCrop WRITE setSourceCrop NOTIFY sourceCropChanged)
public:
    explicit TextureSurface(QQuickItem* parent=nullptr):QQuickItem(parent){
        setFlag(ItemHasContents);
        setAcceptedMouseButtons(Qt::NoButton);
    }
    FrameSource* source()const{return frames;}
    void setSource(FrameSource* value){
        if(frames==value)return;
        if(frames)disconnect(frames,nullptr,this,nullptr);
        frames=value;
        if(frames){
            connect(frames,&FrameSource::frameReady,this,&TextureSurface::refresh);
            connect(frames,&QObject::destroyed,this,[this]{frames=nullptr;refresh();});
        }
        refresh();
        emit sourceChanged();
    }
    QRect sourceCrop()const{return crop;}
    void setSourceCrop(QRect value){
        if(crop==value)return;
        crop=value;
        if(lease)update();
        emit sourceCropChanged();
    }
signals:
    void sourceChanged();
    void sourceCropChanged();
protected:
    QSGNode* updatePaintNode(QSGNode* old,UpdatePaintNodeData*)override;
private:
    void refresh(){
        auto next=frames?frames->textureFrame():nullptr;
        if(!next&&!lease)return;
        lease=std::move(next);
        update();
    }
    QPointer<FrameSource> frames;
    QRect crop;
    std::shared_ptr<FrameStore::Lease> lease;
};
