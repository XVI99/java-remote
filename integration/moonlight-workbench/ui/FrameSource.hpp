#pragma once

#include "FrameStore.hpp"
#include "FrameTiming.hpp"
#include <QObject>
#include <QTimer>
#include <QElapsedTimer>
#ifdef Q_OS_WIN
#include <QWinEventNotifier>
#endif
#include <QAbstractVideoBuffer>
#include <QVideoFrame>
#include <QVideoFrameFormat>

class FrameSource : public QObject {
    Q_OBJECT
    Q_PROPERTY(bool available READ available NOTIFY changed)
    Q_PROPERTY(double receivedFps READ receivedFps NOTIFY changed)
    Q_PROPERTY(quint64 receivedFrames READ receivedFrames NOTIFY changed)
public:
    explicit FrameSource(QObject* parent=nullptr):QObject(parent){
        timer.setTimerType(Qt::PreciseTimer);
        pacing.setTimerType(Qt::PreciseTimer);
        pacing.setSingleShot(true);
        connect(&timer,&QTimer::timeout,this,&FrameSource::pull);
        connect(&pacing,&QTimer::timeout,this,&FrameSource::pull);
    }
    bool available()const{return bool(frame);}
    std::shared_ptr<FrameStore::Lease> textureFrame()const {
        return frame && frame->store->gpu() ? frame : nullptr;
    }
    double receivedFps()const{return fps;}
    quint64 receivedFrames()const{return frames;}
    void bind(const QString& session){
        stopNotifications();
        store.reset();frame.reset();key=session;specification=0;frames=sampleFrames=0;fps=0;
        sample.start();emit changed();emit frameReady();
    }
    void updateSpecification(quint64 spec,int requestedFps=0){
        if (!spec || key.isEmpty()) return;
        if (spec == specification) {
            // FPS-only changes reuse the decoder surface and the same IPC generation.
            if (timingFps != requestedFps) {
                pacing.stop();
                timing.reset(timingFps = requestedFps);
                pull();
            }
            return;
        }
        auto next=FrameStore::attach(FrameStore::name(key,spec));
        if(!next)return;
        stopNotifications();
        store=std::move(next);specification=spec;
        timing.reset(timingFps = requestedFps);
        clock.start();
        int watchdog=4;
#ifdef Q_OS_WIN
        if(auto event=store->frameEvent()){
            notifier=std::make_unique<QWinEventNotifier>(event);
            connect(notifier.get(),&QWinEventNotifier::activated,this,[this]{pull();});
            if(notifier->isEnabled())watchdog=250;
        }
#endif
        timer.start(watchdog);
        pull();
    }
    QRect crop(const QRectF& normalized,const QSizeF& canvas)const{
        if(!frame)return {};
        const auto& layout=frame->layout();
        QRectF available(layout.left,layout.top,layout.visibleWidth,layout.visibleHeight);
        if(canvas.width()>0&&canvas.height()>0){
            const auto scaled=canvas.scaled(available.size(),Qt::KeepAspectRatio);
            available=QRectF(available.center()-QPointF(scaled.width()/2,scaled.height()/2),scaled);
        }
        const QRectF region=normalized.isEmpty()?QRectF(0,0,1,1):normalized;
        // Round shared edges identically so adjacent crops never expose a neighbour's column.
        const auto x = [&](double v){ return qRound(available.x() + v * available.width()); };
        const auto y = [&](double v){ return qRound(available.y() + v * available.height()); };
        return QRect(x(region.left()), y(region.top()), x(region.right()) - x(region.left()), y(region.bottom()) - y(region.top()))
                      .intersected(QRect(layout.left,layout.top,layout.visibleWidth,layout.visibleHeight));
    }
    QSize referenceSize()const{return frame?QSize(frame->layout().visibleWidth,frame->layout().visibleHeight):QSize();}
    QSize frameSize()const{return frame?QSize(frame->layout().width,frame->layout().height):QSize();}
    QPoint referenceOrigin()const{return frame?QPoint(frame->layout().left,frame->layout().top):QPoint();}
    QVideoFrame videoFrame(const QRectF& normalized,const QSizeF& canvas)const{
        return frameForOutput(crop(normalized,canvas));
    }
    QVideoFrame frameForOutput(const QRect& region)const{
        if(!frame||frame->store->gpu()||region.isEmpty())return {};
        const auto& layout=frame->layout();
        QVideoFrameFormat::PixelFormat pixel=QVideoFrameFormat::Format_Invalid;
        switch(layout.format){
        case FrameStore::Nv12:pixel=QVideoFrameFormat::Format_NV12;break;
        case FrameStore::P010:pixel=QVideoFrameFormat::Format_P010;break;
        case FrameStore::Yuv420:pixel=QVideoFrameFormat::Format_YUV420P;break;
        case FrameStore::Yuv420Ten:pixel=QVideoFrameFormat::Format_YUV420P10;break;
        case FrameStore::Bgra:pixel=QVideoFrameFormat::Format_BGRA8888;break;
        }
        // Map only this window's rows and columns. Older mappings with no
        // guard row and odd YUV chroma boundaries retain the full-frame path.
        const QRect full(0,0,layout.width,layout.height);
        if(!full.contains(region))return {};
        const auto view=canMapRegion(layout,region)?region:full;
        QVideoFrameFormat format(view.size(),pixel);
        format.setColorRange(layout.colorRange==2?QVideoFrameFormat::ColorRange_Full:QVideoFrameFormat::ColorRange_Video);
        format.setColorSpace(layout.colorSpace==9||layout.colorSpace==10?QVideoFrameFormat::ColorSpace_BT2020:
                             layout.colorSpace==5||layout.colorSpace==6?QVideoFrameFormat::ColorSpace_BT601:QVideoFrameFormat::ColorSpace_BT709);
        format.setColorTransfer(layout.colorTransfer==16?QVideoFrameFormat::ColorTransfer_ST2084:
                                layout.colorTransfer==18?QVideoFrameFormat::ColorTransfer_STD_B67:QVideoFrameFormat::ColorTransfer_BT709);
        return QVideoFrame(std::make_unique<Buffer>(frame,format,view));
    }
signals:
    void frameReady();
    void changed();
private:
    void stopNotifications(){
        pacing.stop();
        timer.stop();
        clock.invalidate();
#ifdef Q_OS_WIN
        notifier.reset(); // unregister before releasing the mapping's event handle
#endif
    }
    void pull(){
        if(!store)return;
        const bool newFrame=!frame || frame->store!=store ||
            store->header()->sequence.load(std::memory_order_acquire)>
            store->header()->frameSlots[frame->slot].sequence.load(std::memory_order_relaxed);
        if(newFrame){
            const auto remaining=timing.wait(clock.nsecsElapsed()/1000);
            if(remaining>=1000){
                if(!pacing.isActive())pacing.start(int(remaining/1000));
                return;
            }
        }
        if(auto latest=store->latest()){
            pacing.stop();
            timing.displayed(clock.nsecsElapsed()/1000);
            if(!frames)sample.restart();
            frame=std::move(latest);++frames;++sampleFrames;
            emit frameReady();
            if(frames==1)emit changed();
        }
        if(sample.elapsed()>=1000){
            fps=sampleFrames*1000.0/sample.restart();sampleFrames=0;emit changed();
        }
    }
    static int planeOffset(const FrameStore::Layout& layout,const QRect& view,int plane){
        const int y=plane?view.y()/2:view.y();
        const int x=plane&&(layout.format==FrameStore::Yuv420||layout.format==FrameStore::Yuv420Ten)
            ?view.x()/2:view.x();
        const int bytes=layout.format==FrameStore::Bgra ? 4 :
            (layout.format==FrameStore::P010||layout.format==FrameStore::Yuv420Ten ? 2 : 1);
        return y*layout.strides[plane]+x*bytes;
    }
    static int planeBytes(const FrameStore::Layout& layout,const QRect& view,int plane){
        return layout.strides[plane]*(plane?(view.height()+1)/2:view.height());
    }
    static bool canMapRegion(const FrameStore::Layout& layout,const QRect& view){
        if(layout.format!=FrameStore::Bgra && ((view.x()|view.y()|view.width()|view.height())&1))return false;
        for(int plane=0;plane<layout.planes;++plane){
            if(planeOffset(layout,view,plane)>layout.sizes[plane]-planeBytes(layout,view,plane))return false;
        }
        return true;
    }
    class Buffer:public QAbstractVideoBuffer{
    public:
        Buffer(std::shared_ptr<FrameStore::Lease> frame,QVideoFrameFormat format,const QRect& view)
            :lease(std::move(frame)),value(std::move(format)){
            const auto& layout=lease->layout();
            planes.planeCount=layout.planes;
            for(int i=0;i<layout.planes;++i){
                planes.data[i]=lease->data()+layout.offsets[i]+planeOffset(layout,view,i);
                planes.bytesPerLine[i]=layout.strides[i];
                planes.dataSize[i]=planeBytes(layout,view,i);
            }
        }
        QVideoFrameFormat format()const override{return value;}
        MapData map(QVideoFrame::MapMode mode)override{
            return mode==QVideoFrame::ReadOnly?planes:MapData{};
        }
    private:
        std::shared_ptr<FrameStore::Lease> lease;
        QVideoFrameFormat value;
        MapData planes{};
    };
    QTimer timer,pacing;
    QElapsedTimer sample,clock;
    FrameTiming timing;
    int timingFps=0;
    QString key;
    quint64 specification=0,frames=0,sampleFrames=0;
    double fps=0;
    std::shared_ptr<FrameStore> store;
    std::shared_ptr<FrameStore::Lease> frame;
#ifdef Q_OS_WIN
    std::unique_ptr<QWinEventNotifier> notifier;
#endif
};
