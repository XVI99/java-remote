#pragma once

#include "FrameStore.hpp"
#include <QObject>
#include <QTimer>
#include <QElapsedTimer>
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
        timer.setTimerType(Qt::PreciseTimer);timer.setInterval(8);
        connect(&timer,&QTimer::timeout,this,[this]{
            if(!store)return;
            auto latest=store->latest();
            if(!latest)return;
            frame=std::move(latest);++frames;++sampleFrames;
            if(sample.elapsed()>=1000){fps=sampleFrames*1000.0/sample.restart();sampleFrames=0;emit changed();}
            emit frameReady();
            if(frames==1)emit changed();
        });
    }
    bool available()const{return bool(frame);}
    double receivedFps()const{return fps;}
    quint64 receivedFrames()const{return frames;}
    void bind(const QString& session){
        timer.stop();store.reset();frame.reset();key=session;specification=0;frames=sampleFrames=0;fps=0;
        sample.start();emit changed();emit frameReady();
        if(!key.isEmpty())timer.start();
    }
    void updateSpecification(quint64 spec){
        if(!spec||spec==specification||key.isEmpty())return;
        auto next=FrameStore::attach(FrameStore::name(key,spec));
        if(!next)return;
        store=std::move(next);specification=spec;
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
        return QRectF(available.x()+region.x()*available.width(),available.y()+region.y()*available.height(),
                      region.width()*available.width(),region.height()*available.height()).toAlignedRect()
                      .intersected(QRect(layout.left,layout.top,layout.visibleWidth,layout.visibleHeight));
    }
    QSize referenceSize()const{return frame?QSize(frame->layout().visibleWidth,frame->layout().visibleHeight):QSize();}
    QSize frameSize()const{return frame?QSize(frame->layout().width,frame->layout().height):QSize();}
    QPoint referenceOrigin()const{return frame?QPoint(frame->layout().left,frame->layout().top):QPoint();}
    QVideoFrame videoFrame(const QRectF& normalized,const QSizeF& canvas)const{
        if(!frame)return {};
        const auto& layout=frame->layout();
        QVideoFrameFormat::PixelFormat pixel=QVideoFrameFormat::Format_Invalid;
        switch(layout.format){
        case FrameStore::Nv12:pixel=QVideoFrameFormat::Format_NV12;break;
        case FrameStore::P010:pixel=QVideoFrameFormat::Format_P010;break;
        case FrameStore::Yuv420:pixel=QVideoFrameFormat::Format_YUV420P;break;
        case FrameStore::Yuv420Ten:pixel=QVideoFrameFormat::Format_YUV420P10;break;
        case FrameStore::Bgra:pixel=QVideoFrameFormat::Format_BGRA8888;break;
        }
        QVideoFrameFormat format(QSize(layout.width,layout.height),pixel);
        Q_UNUSED(normalized);Q_UNUSED(canvas);
        format.setColorRange(layout.colorRange==2?QVideoFrameFormat::ColorRange_Full:QVideoFrameFormat::ColorRange_Video);
        format.setColorSpace(layout.colorSpace==9||layout.colorSpace==10?QVideoFrameFormat::ColorSpace_BT2020:
                             layout.colorSpace==5||layout.colorSpace==6?QVideoFrameFormat::ColorSpace_BT601:QVideoFrameFormat::ColorSpace_BT709);
        format.setColorTransfer(layout.colorTransfer==16?QVideoFrameFormat::ColorTransfer_ST2084:
                                layout.colorTransfer==18?QVideoFrameFormat::ColorTransfer_STD_B67:QVideoFrameFormat::ColorTransfer_BT709);
        return QVideoFrame(std::make_unique<Buffer>(frame,format));
    }
signals:
    void frameReady();
    void changed();
private:
    class Buffer:public QAbstractVideoBuffer{
    public:
        Buffer(std::shared_ptr<FrameStore::Lease> lease,QVideoFrameFormat format):lease(std::move(lease)),value(std::move(format)){}
        QVideoFrameFormat format()const override{return value;}
        MapData map(QVideoFrame::MapMode mode)override{
            if(mode!=QVideoFrame::ReadOnly)return {};
            MapData result;
            const auto& layout=lease->layout();result.planeCount=layout.planes;
            for(int i=0;i<layout.planes;++i){result.data[i]=lease->data()+layout.offsets[i];result.bytesPerLine[i]=layout.strides[i];result.dataSize[i]=layout.sizes[i];}
            return result;
        }
    private:
        std::shared_ptr<FrameStore::Lease> lease;
        QVideoFrameFormat value;
    };
    QTimer timer;
    QElapsedTimer sample;
    QString key;
    quint64 specification=0,frames=0,sampleFrames=0;
    double fps=0;
    std::shared_ptr<FrameStore> store;
    std::shared_ptr<FrameStore::Lease> frame;
};
