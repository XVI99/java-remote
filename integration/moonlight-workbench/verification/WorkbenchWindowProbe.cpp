#include "RemoteSession.hpp"
#include "PeerServices.hpp"
#include "StreamPolicy.hpp"
#include "RemoteWorkspace.hpp"
#include "RemoteVideoItem.hpp"
#include <tuple>
#include "WorkbenchInputState.hpp"
#include <QElapsedTimer>
#include <QEventLoop>
#include <QTimer>
#include <QUuid>
#include <QGuiApplication>
#include <QStyleHints>
#include <QQuickItem>
#include <QQuickWindow>
#include <QTest>
#include <QThread>
#include <QSignalSpy>
#include <QShortcut>
#include <algorithm>
#ifdef Q_OS_WIN
#include <QtCore/qt_windows.h>
#endif

extern "C" {
#include <libavutil/frame.h>
#include <libavutil/hwcontext.h>
}
bool publishWorkbenchFrame(const AVFrame* frame);

static bool verifyFrameRemapping(WorkbenchChannel& channel) {
    auto publish=[&](int width, int crop, AVColorSpace space){
        AVFrame* frame=av_frame_alloc();
        if(!frame)return false;
        frame->width=width; frame->height=64; frame->format=AV_PIX_FMT_NV12;
        frame->crop_left=crop; frame->colorspace=space;
        bool ok=av_frame_get_buffer(frame,64)>=0;
        if(ok){
            for(int plane=0;plane<2;plane++) memset(frame->data[plane],128,frame->linesize[plane]*(64>>plane));
            ok=publishWorkbenchFrame(frame);
        }
        av_frame_free(&frame);
        return ok;
    };
    if(!publish(128,0,AVCOL_SPC_BT709))return false;
    const auto a=channel.frameSpecification();
    auto pinned=FrameStore::attach(FrameStore::name(channel.key(),a));
    if(!pinned||!publish(192,0,AVCOL_SPC_BT709)||!publish(128,0,AVCOL_SPC_BT709))return false;
    const auto again=channel.frameSpecification();
    if(a==again||!publish(128,0,AVCOL_SPC_BT709)||channel.frameSpecification()!=again)return false;
    if(!publish(128,4,AVCOL_SPC_BT2020_NCL)||channel.frameSpecification()==again)return false;
    auto next=FrameStore::attach(FrameStore::name(channel.key(),channel.frameSpecification()));
    return next&&next->header()->layout.left==4&&next->header()->layout.visibleWidth==124&&
        next->header()->layout.colorSpace==AVCOL_SPC_BT2020_NCL&&pinned->header()->layout.left==0;
}

static bool verifyViewBuffers(){
    // A strided view must not run off the last scanline of any plane. Exercise
    // formats which do not use the native shared-texture fast path as well.
    for(auto format : {FrameStore::Bgra,FrameStore::Nv12,FrameStore::P010,
                       FrameStore::Yuv420,FrameStore::Yuv420Ten}){
        for(bool guard:{false,true}){
            FrameStore::Layout layout;
            layout.width=layout.visibleWidth=128;layout.height=layout.visibleHeight=64;
            layout.format=format;
            const bool planar=format==FrameStore::Yuv420 || format==FrameStore::Yuv420Ten;
            const bool ten=format==FrameStore::P010 || format==FrameStore::Yuv420Ten;
            layout.planes=format==FrameStore::Bgra?1:planar?3:2;
            int bytes=0;
            for(int i=0;i<layout.planes;++i){
                const int width=i&&planar?64:128;
                layout.strides[i]=width*(format==FrameStore::Bgra?4:ten?2:1);
                layout.offsets[i]=bytes;
                layout.sizes[i]=layout.strides[i]*((i?32:64)+int(guard));
                bytes+=layout.sizes[i];
            }
            const QString key=QUuid::createUuid().toString(QUuid::WithoutBraces);
            auto store=FrameStore::create(FrameStore::name(key,1),layout,bytes);
            if(!store)return false;
            const int slot=store->acquireWrite();
            if(slot<0)return false;
            memset(store->pixels(slot),0,bytes);
            for(int i=0;i<layout.planes;++i){
                const int stride=layout.strides[i];
                auto* plane=store->pixels(slot)+layout.offsets[i];
                plane[(i?16:32)*stride+stride/2]=uchar(31+i);
                plane[(i?32:64)*stride-1]=uchar(91+i);
            }
            store->publish(slot);
            FrameSource frames;
            frames.bind(key);
            frames.updateSpecification(1,60);
            if(!frames.available() || frames.frameForOutput(QRect(-1,0,128,64)).isValid())return false;
            if(format!=FrameStore::Bgra && frames.frameForOutput(QRect(1,1,64,32)).size()!=QSize(128,64))return false;
            auto view=frames.frameForOutput(QRect(64,32,64,32));
            if(view.size()!=(guard?QSize(64,32):QSize(128,64)))return false;
            frames.bind({});
            store.reset(); // the returned frame must keep its own mapping alive
            if(!view.map(QVideoFrame::ReadOnly)||view.planeCount()!=layout.planes)return false;
            for(int i=0;i<layout.planes;++i){
                const int stride=layout.strides[i],rows=guard?(i?16:32):(i?32:64);
                if(view.bytesPerLine(i)!=stride || view.mappedBytes(i)!=rows*stride)return false;
                if(guard && (view.bits(i)[0]!=31+i || view.bits(i)[(rows-1)*stride+stride/2-1]!=91+i))return false;
            }
            view.unmap();
        }
    }
    qInfo("PASS strided display buffers, 8/10-bit luma and chroma, last pixel, lease and safe fallbacks");
    return true;
}

static bool verifyTextPolicy() {
    TextSyncPolicy p;
    using Action=TextSyncPolicy::Action;
    QJsonObject r{{"sessionAccess",true},{"textScope","4294967297"},{"clipboardRevision","1"}};
    if(p.observe(r,false)!=Action::Idle || !p.currentScope().isEmpty() ||
       p.observe(r,true)!=Action::Idle || p.observe(r,true)!=Action::Idle)return false;
    r["clipboardRevision"]="2";
    if(p.observe(r,true)!=Action::Download)return false;
    p.accept("2");
    if(p.observe(r,true)!=Action::Idle)return false;
    r["textScope"]="0";
    if(p.observe(r,true)!=Action::Idle || !p.currentScope().isEmpty() ||
       p.observe({},true)!=Action::Idle)return false;
    r["textScope"]="4294967299";
    if(p.observe(r,true)!=Action::Idle || p.previous()!="2")return false;
    p.reset();
    if(p.observe({},true)!=Action::Baseline)return false;
    p.accept("3");
    return p.observe({},true)==Action::Download && p.observe({},false)==Action::Idle;
}

// A real D3D11 texture in a separate worker, containing a synthetic two-screen
// NV12 pattern. No OS capture, physical input, device list or network traffic.
static int textureFixture(WorkbenchChannel& channel) {
    struct Buffers {
        AVBufferRef *device=nullptr,*pool=nullptr;
        AVFrame *cpu=av_frame_alloc(),*gpu=av_frame_alloc();
        ~Buffers(){av_frame_free(&cpu);av_frame_free(&gpu);av_buffer_unref(&pool);av_buffer_unref(&device);}
    } b;
    if(!b.cpu||!b.gpu||av_hwdevice_ctx_create(&b.device,AV_HWDEVICE_TYPE_D3D11VA,nullptr,nullptr,0)<0)return 21;
    b.pool=av_hwframe_ctx_alloc(b.device);
    if(!b.pool)return 22;
    auto* context=reinterpret_cast<AVHWFramesContext*>(b.pool->data);
    context->format=AV_PIX_FMT_D3D11;context->sw_format=AV_PIX_FMT_NV12;
    context->width=5120;context->height=1536;
    context->initial_pool_size=1;
    b.cpu->width=context->width;b.cpu->height=context->height;b.cpu->format=AV_PIX_FMT_NV12;
    if(av_hwframe_ctx_init(b.pool)<0||av_hwframe_get_buffer(b.pool,b.gpu,0)<0||
       av_frame_get_buffer(b.cpu,64)<0)return 23;
    for(int y=0;y<b.cpu->height;++y){
        auto* row=b.cpu->data[0]+y*b.cpu->linesize[0];
        memset(row,69,2560);memset(row+2560,88,2560);
    }
    for(int y=0;y<b.cpu->height/2;++y){
        auto* row=b.cpu->data[1]+y*b.cpu->linesize[1];
        for(int x=0;x<5120;x+=2){row[x]=x<2560?151:119;row[x+1]=x<2560?104:101;}
    }
    if(av_hwframe_transfer_data(b.gpu,b.cpu,0)<0)return 24;
    b.gpu->height=1440;b.gpu->colorspace=AVCOL_SPC_BT709;b.gpu->color_range=
        qEnvironmentVariableIsSet("JRC_WORKBENCH_VERIFY_TEXTURE_FULL")?AVCOL_RANGE_JPEG:AVCOL_RANGE_MPEG;
    channel.setFrameRate(60);
    QElapsedTimer elapsed;elapsed.start();
    qint64 next=0;
    while(elapsed.elapsed()<150000){
        if(channel.take()&WorkbenchChannel::Close)return 0;
        if(elapsed.nsecsElapsed()/1000>=next){
            if(!publishWorkbenchFrame(b.gpu))return 25;
            next+=16667;
            channel.publish(false,false,true,false,false,1);
        }
        QThread::msleep(1);
    }
    return 26;
}

// One synthetic 2K/60 producer. It never creates a network connection or injects host input.
int runWorkbenchViewerFixture(){
    WorkbenchChannel channel;if(!channel.attach())return 2;
    if(!verifyTextPolicy()||!verifyFrameRemapping(channel))return 5;
    if(qEnvironmentVariableIsSet("JRC_WORKBENCH_VERIFY_TEXTURE"))return textureFixture(channel);
    const bool route = qEnvironmentVariableIsSet("JRC_WORKBENCH_VERIFY_ROUTE");
    const auto choice = qEnvironmentVariable("JRC_WORKBENCH_SCREEN");
    const auto view = StreamPolicy::plan({
        QJsonObject{{"id","one"},{"x",-2560},{"y",0},{"width",2560},{"height",1440},{"screenKey","18446744073709551615"}},
        QJsonObject{{"id","two"},{"x",0},{"y",0},{"width",2560},{"height",1440},{"screenKey","9007199254741011"}}},
        QSize(2560,1440), route? choice : QStringLiteral("all"));
    channel.setFrameRate(60);
    if(route) channel.setScreen(view.key,view.selectable);
    const auto raster = view.size;
    if (raster != QSize(view.key.isEmpty()?5120:2560,1440)) return 4;
    FrameStore::Layout layout;layout.width=raster.width();layout.height=raster.height();layout.format=FrameStore::Bgra;
    layout.planes=1;layout.strides[0]=layout.width*4;layout.sizes[0]=layout.strides[0]*(layout.height+1);
    layout.visibleWidth=layout.width;layout.visibleHeight=layout.height;layout.colorRange=2;layout.colorSpace=1;
    const auto spec=FrameStore::nextGeneration();
    auto frames=FrameStore::create(FrameStore::name(channel.key(),spec),layout,layout.sizes[0]);if(!frames)return 3;
    for(int slot=0;slot<FrameStore::SlotCount;++slot){
        auto* pixels=reinterpret_cast<quint32*>(frames->pixels(slot));
        for(int y=0;y<1440;++y){
            auto* row = pixels+y*layout.width;
            std::fill_n(row,2560,view.key==QStringLiteral("9007199254741011")?0xff236441u:0xff14466eu);
            if(layout.width==5120)std::fill_n(row+2560,2560,0xff236441u);
        }
    }
    channel.setFrameSpecification(spec);
    bool control=qEnvironmentVariable("JRC_WORKBENCH_CONTROL")!=QStringLiteral("0");
    WorkbenchInputState input([](const WorkbenchChannel::Input&){});
    QElapsedTimer clock;clock.start();qint64 nextFrame=0;quint32 counter=0;
    channel.setRateLimit(32000);
    StreamPolicy::LiveRate live(qEnvironmentVariableIntValue("JRC_WORKBENCH_ADAPTIVE") == 1);
    while(clock.elapsed()<360000){
        live.update(clock.elapsed(),channel.takeRate(),0,12,2);
        channel.rateTelemetry(live.automatic(),0,live.ratio());
        const auto command=channel.take();if(command&WorkbenchChannel::Close)break;
        if(command&WorkbenchChannel::Watch){control=false;input.release();}
        if(command&WorkbenchChannel::Control)control=true;
        WorkbenchChannel::Input event;while(channel.takeInput(event))input.accept(event,control);
        if(clock.nsecsElapsed()/1000>=nextFrame){
            nextFrame+=16667;const int slot=frames->acquireWrite();
            if(slot>=0){reinterpret_cast<quint32*>(frames->pixels(slot))[0]=0xff000000u|(++counter&0xff);frames->publish(slot);}
        }
        channel.telemetry(12,2,counter,0);channel.publish(control,false,true,false,false,1);QThread::msleep(1);
    }
    input.release();channel.publish(control,false,true,false,false,2);return 0;
}

namespace {
template<typename F>bool waitFor(F condition){QElapsedTimer t;t.start();while(!condition()&&t.elapsed()<8000)QTest::qWait(25);return condition();}
DisplayGroup* groupAt(RemoteWorkspace* workspace,int row){return workspace->groups().value(row).value<DisplayGroup*>();}
QQuickWindow* windowFor(DisplayGroup* group){return group?qobject_cast<QQuickWindow*>(group->window.data()):nullptr;}
bool colorIs(QQuickWindow* window,bool right,bool single=false){
    auto* video=window?window->findChild<QQuickItem*>(QStringLiteral("remoteVideoInput")):nullptr;if(!video)return false;
    if (video->property("sourceCrop").toRect() != QRect(right && !single ? 2560 : 0, 0, 2560, 1440)) return false;
    const auto image=window->grabWindow();if(image.isNull())return false;
    const auto point=video->mapToScene(QPointF(video->width()/2,video->height()/2));
    const auto color=image.pixelColor(qRound(point.x()*image.width()/window->width()),qRound(point.y()*image.height()/window->height()));
    return right?color.green()>75&&color.red()>25&&color.blue()<90:color.blue()>85&&color.red()<35&&color.green()<90;
}
bool checkViewerOverlays(QQuickWindow* window,RemoteSession* session,const QString& directory){
    auto* video=window->findChild<RemoteVideoItem*>("remoteVideoInput");
    auto* output=window->findChild<QQuickItem*>("remoteVideoOutput");
    auto* toolbar=window->findChild<QQuickItem*>("remoteToolbar");
    auto* collapse=window->findChild<QQuickItem*>("remoteCollapseToolbar");
    auto* expand=window->findChild<QQuickItem*>("remoteExpandToolbar");
    auto* stats=window->findChild<QQuickItem*>("remoteNetworkOverlay");
    if(!video||!output||!toolbar||!collapse||!expand||!stats||stats->isVisible())return false;
    window->requestActivate();
    if(!waitFor([&]{return window->isActive()&&video->controlling()&&!video->contentRect().isEmpty();}))return false;
    const auto bounds=[](QQuickItem* item){return item->mapRectToScene(QRectF(QPointF(),item->size()));};
    auto* services=window->property("services").value<PeerServices*>();
    if(!services)return false;
    services->verificationMetadata("off",true,24600);
    const auto expanded=bounds(video);
    QSignalSpy input(session,&RemoteSession::verificationInput);
    auto remoteButtons=[&]{
        QList<int> buttons;
        for(const auto& event:input)
            if(event[0].toInt()==WorkbenchChannel::Button)buttons.append(event[2].toInt());
        return buttons;
    };
    auto clickLocal=[&](QQuickItem* button){
        if(!button||!button->isVisible()||!button->window()||bounds(button).isEmpty())return false;
        input.clear();
        QTest::mouseClick(button->window(),Qt::LeftButton,Qt::NoModifier,bounds(button).center().toPoint());
        return remoteButtons().isEmpty();
    };
    auto checkStats=[&](const QString& screenshot){
        const auto area=bounds(video),frame=bounds(output),picture=video->mapRectToScene(video->contentRect());
        const auto center=picture.center().toPoint();
        QTest::mouseMove(window,center);
        QTest::mouseClick(window,Qt::LeftButton,Qt::NoModifier,center); // Focus for hover delivery.
        QSignalSpy resized(video,&RemoteVideoItem::contentRectChanged);
        auto showStats=[&](bool visible){
            if(!window->setProperty("detailedNetwork",visible))return false;
            QTest::qWait(120); // Allow deferred layout and telemetry updates.
            if(stats->isVisible()==visible&&resized.isEmpty()&&bounds(video)==area&&bounds(output)==frame)return true;
            qCritical()<<"Stats visibility or video geometry changed unexpectedly"<<screenshot<<visible
                       <<area<<bounds(video)<<frame<<bounds(output)<<picture<<video->mapRectToScene(video->contentRect());
            return false;
        };
        if(!showStats(true))return false;
        auto* fps=stats->findChild<QQuickItem*>("networkDeliveredFps");
        if(!fps || fps->property("truncated").toBool()){
            qCritical()<<"Network FPS label truncated";return false;
        }
        const auto panel=bounds(stats);
        if(panel.isEmpty()||!picture.contains(panel)||picture.right()-panel.right()>32||picture.bottom()-panel.bottom()>32){
            qCritical()<<"Stats outside bottom-right of video"<<panel<<picture;return false;
        }
        if(!window->grabWindow().save(directory+screenshot))return false;
        const auto target=panel.center().toPoint();
        const auto crop=video->sourceCrop();
        const auto x=crop.x()+(target.x()-picture.x())*crop.width()/picture.width();
        const auto y=crop.y()+(target.y()-picture.y())*crop.height()/picture.height();
        QTest::mouseMove(window,target-QPoint(12,0));
        QTest::qWait(40);
        input.clear();
        QTest::mouseMove(window,target);
        const auto atTarget=[&](const auto& event){
            return event[0].toInt()==WorkbenchChannel::Pointer&&qAbs(event[1].toInt()-x)<3&&qAbs(event[2].toInt()-y)<3;
        };
        if(!waitFor([&]{return std::any_of(input.cbegin(),input.cend(),atTarget);})){
            qCritical()<<"Stats blocked pointer movement"<<target<<x<<y<<video->hasActiveFocus()<<input.mid(0,4);return false;
        }
        input.clear();
        QTest::mouseClick(window,Qt::LeftButton,Qt::NoModifier,target);
        if(remoteButtons()!=QList<int>{1,0}){qCritical()<<"Stats blocked remote click";return false;}
        return showStats(false);
    };
    auto toolbarReady=[&]{
        return !window->property("toolbarCollapsed").toBool()&&toolbar->isVisible()&&collapse->isVisible()&&!expand->isVisible();
    };
    if(!toolbarReady()||!checkStats(QStringLiteral("/toolbar-stats.png"))||!clickLocal(collapse)||
       !waitFor([&]{return window->property("toolbarCollapsed").toBool()&&!toolbar->isVisible()&&
                          expand->isVisible()&&video->height()>expanded.height();})||
       !checkStats(QStringLiteral("/collapsed-stats.png"))||!clickLocal(expand)||
       !waitFor([&]{return toolbarReady()&&bounds(video)==expanded;}))return false;
    qInfo("Viewer QA: toolbar toggle, stable video geometry and network overlay pointer and click delivery PASS");

    auto* center=window->findChild<QObject*>("remoteControlCenter");
    auto* toggle=window->findChild<QObject*>("remoteToggleFullscreen");
    auto* floating=window->findChild<QQuickItem*>("remoteFloatingButton");
    auto* menu=window->findChild<QObject*>("remoteFloatingMenu");
    if(!center||!toggle||!floating||!menu||floating->isVisible())return false;
    auto centerOpen=[&]{return center->property("opened").toBool();};
    auto menuVisible=[&]{return menu->property("visible").toBool();};
    if(!clickLocal(window->findChild<QQuickItem*>("remoteControlCenterButton"))||!waitFor(centerOpen))return false;
    auto* privacy=window->findChild<QQuickItem*>("remotePrivacySwitch");
    auto* network=window->findChild<QQuickItem*>("remoteNetworkToggle");
    auto* slider=window->findChild<QQuickItem*>("remoteNetworkTransparency");
    if(!privacy||!network||!slider)return false;
    auto* automatic=window->findChild<QQuickItem*>("remoteAutomatic");
    auto* presets=window->findChild<QQuickItem*>("remoteRatePresets");
    auto* rateSlider=window->findChild<QQuickItem*>("remoteBitrate");
    if (!automatic || !presets || !rateSlider || !session->liveBitrateSupported()) return false;
    QTest::qWait(220);
    QSignalSpy restarted(session,&RemoteSession::connectionStarted);
    QSignalSpy resized(video,&RemoteVideoItem::contentRectChanged);
    QSignalSpy hidden(center,SIGNAL(visibleChanged()));
    const auto height = center->property("height");
    if (!session->metrics().value("adaptive").toBool() || !automatic->property("checked").toBool()) {
        qCritical("A fresh session did not use adaptive streaming"); return false;
    }
    for (bool enabled : {false,true,false,true,false}) {
        if (!clickLocal(automatic) || !waitFor([&]{
            return session->metrics().value("adaptive").toBool()==enabled;
        })) { qCritical()<<"Live automatic rate transition failed"<<enabled; return false; }
        QTest::qWait(210);
        window->grabWindow().save(directory+(enabled ? QStringLiteral("/quality-auto.png") : QStringLiteral("/quality-manual.png")));
        if (!centerOpen() || center->property("height")!=height || !restarted.isEmpty() ||
            !resized.isEmpty() || !hidden.isEmpty() || !window->isActive()) {
            qCritical()<<"Live toggle disturbed popup or session"<<height<<center->property("height");return false;
        }
    }
    const auto pos=bounds(presets);
    QTest::mouseClick(window,Qt::LeftButton,Qt::NoModifier,QPoint(int(pos.left()+pos.width()/6),int(pos.center().y())));
    if (!waitFor([&]{return session->metrics().value("ratePermille").toInt()==250;}) || !restarted.isEmpty()) {
        qCritical()<<"Live 8 Mbps selection failed";return false;
    }
    rateSlider->forceActiveFocus(Qt::TabFocusReason);
    QTest::keyClick(window,Qt::Key_Right);
    if (!waitFor([&]{return session->metrics().value("ratePermille").toInt()>250;}) || !restarted.isEmpty()) {
        qCritical()<<"Live slider keyboard input failed";return false;
    }
    if (session->setLiveBitrate(40000,false) || session->setLiveBitrate(2000,false))return false;
    qInfo("Viewer QA: adaptive default, live automatic rate x5, preset, manual keyboard, bounds, stable popup and uninterrupted session PASS");
    center->setProperty("section",1);
    QTest::qWait(180);
    QSignalSpy requests(session,&RemoteSession::verificationPrivacyRequest);
    // Only the synthetic stream receives commands. The UI waits for peer confirmation in both directions.
    for(bool enable:{true,false}){
        requests.clear();
        if(!clickLocal(privacy)||requests.size()!=1||requests.first()[0].toBool()!=enable||
           privacy->isEnabled()||privacy->property("checked").toBool()==enable)return false;
        services->verificationMetadata(enable?"on":"off",true,24600);
        if(!privacy->isEnabled()||privacy->property("checked").toBool()!=enable)return false;
    }
    services->verificationMetadata("unknown",true,24600);
    if (privacy->isEnabled() || !privacy->property("statusText").toString().contains(QStringLiteral("等待对端")))return false;
    services->verificationMetadata("off",false,24600);
    if(privacy->isEnabled()||!privacy->property("statusText").toString().contains(QStringLiteral("尚未授权")))return false;
    QTest::qWait(160);
    window->grabWindow().save(directory+QStringLiteral("/privacy-unavailable.png"));
    services->verificationMetadata("off",true,24600);
    qInfo("Viewer QA: privacy on/off commands, confirmed status and disabled without authorization PASS");
    const auto originalPicture=video->contentRect();
    center->setProperty("section",2);
    QTest::qWait(180);
    if(!clickLocal(network)||!stats->isVisible()||!slider->isVisible()){
        window->grabWindow().save(directory+QStringLiteral("/network-error.png"));
        qCritical()<<"Network toggle failed"<<bounds(network)<<network->isVisible()<<network->property("checked")<<stats->isVisible()<<slider->isVisible();return false;
    }
    auto* prefs=window->property("appearanceSettings").value<QObject*>();
    if(!prefs)return false;
    const auto oldSolid=prefs->property("solidSurfaces");
    const auto oldContrast=prefs->property("highContrast");
    prefs->setProperty("solidSurfaces",true);
    prefs->setProperty("highContrast",true);
    QTest::qWait(120);
    if(!slider->isEnabled())return false;
    const auto track=bounds(slider);
    const auto checkPixels=[&](int percent){
        QTest::qWait(90);
        const auto panel=bounds(stats);
        const auto frame=window->grabWindow();
        if(frame.isNull()||panel.isEmpty()||!stats->isVisible())return false;
        const auto sample=[&](int dx){
            return frame.pixelColor(qRound((panel.left()+dx)*frame.width()/window->width()),
                                    qRound(panel.center().y()*frame.height()/window->height()));
        };
        const auto videoColor=sample(-6),bg=sample(6);
        const int diff=qAbs(bg.blue()-videoColor.blue());
        frame.save(directory+QStringLiteral("/network-%1.png").arg(percent));
        qInfo()<<"Network pixels at"<<percent<<bg<<videoColor;
        if(prefs->property("networkTransparency").toInt()!=percent)return false;
        if(percent==100)return diff<=3;
        if(percent==0)return diff>40 && qAbs(bg.blue()-35)<5;
        return qAbs(bg.blue()-(videoColor.blue()+35)/2)<=5;
    };
    for(int direction:{1,-1}){
        const auto end=direction==1?track.right()-2:track.left()+2;
        QTest::mouseClick(slider->window(),Qt::LeftButton,Qt::NoModifier,QPoint(int(end),int(track.center().y())));
        const auto alpha=stats->property("color").value<QColor>().alpha();
        if(alpha!=(direction==1?0:255)||video->contentRect()!=originalPicture || !checkPixels(direction==1?100:0)){
            window->grabWindow().save(directory+QStringLiteral("/slider-error.png"));
            qCritical()<<"Opacity endpoint failed"<<track<<direction<<alpha<<slider->property("value")<<video->contentRect()<<originalPicture;return false;
        }
    }
    if(!clickLocal(slider)||qAbs(stats->property("color").value<QColor>().alpha()-128)>3 || !checkPixels(50)){
        qCritical()<<"Opacity midpoint failed"<<track<<slider->property("value")<<stats->property("color");return false;
    }
    QTest::qWait(150);
    slider->window()->grabWindow().save(directory+QStringLiteral("/transparency.png"));
    QTest::mousePress(window,Qt::LeftButton,Qt::NoModifier,track.center().toPoint());
    const auto right=QPoint(qRound(track.right()-2),qRound(track.center().y()));
    for(int i=1;i<=6;++i)QTest::mouseMove(window,track.center().toPoint()+(right-track.center().toPoint())*i/6,20);
    if(!slider->property("pressed").toBool()||!checkPixels(100))return false;
    QTest::mouseRelease(window,Qt::LeftButton,Qt::NoModifier,right);
    QTest::keyClick(window,Qt::Key_Left);
    if(prefs->property("networkTransparency").toInt()!=99)return false;
    prefs->setProperty("solidSurfaces",oldSolid);
    prefs->setProperty("highContrast",oldContrast);
    QTest::qWait(100);
    qInfo("PASS live HUD drag, keyboard and actual pixels in high-contrast solid theme");
    if(!clickLocal(network)||stats->isVisible())return false;
    auto* sync=window->findChild<QQuickItem*>("remoteClipboardSync");
    if (!sync || !sync->isEnabled()) return false;
    const bool wasEnabled=services->clipboardEnabled();
    for (bool enabled : {!wasEnabled,wasEnabled}) {
        if(!clickLocal(sync) || services->clipboardEnabled()!=enabled || sync->property("checked").toBool()!=enabled)
            return false;
    }
    qInfo("Viewer QA: clipboard sync control toggled twice PASS");
    center->setProperty("section",0);
    qInfo("Viewer QA: transparency control 0, 50, 100 percent and stable video geometry PASS");
    if(!QMetaObject::invokeMethod(toggle,"clicked")||!waitFor([&]{
            return window->visibility()==QWindow::FullScreen&&window->isActive()&&!center->property("visible").toBool()&&
                   !toolbar->isVisible()&&!expand->isVisible()&&floating->isVisible()&&video->height()==window->height();
       }))return false;
    QTest::qWait(200);
    if(!session->minimizeWindow()||!waitFor([&]{return session->minimized();})||
       !session->showWindow()||!waitFor([&]{return window->visibility()==QWindow::FullScreen&&window->isActive();})){
        qCritical()<<"Failed to restore fullscreen from workbench"<<window->visibility();return false;
    }
    QTest::qWait(200);
    if(!checkStats(QStringLiteral("/fullscreen-stats.png")))return false;
    // Drop short of the opposite edge. The button must snap the rest of the way without opening its menu.
    const auto start=bounds(floating).center().toPoint();
    const bool toLeft=start.x()>window->width()/2;
    const QPoint drop(toLeft?window->width()/6:window->width()*5/6,window->height()/2);
    input.clear();
    QTest::mousePress(window,Qt::LeftButton,Qt::NoModifier,start);
    QTest::mouseMove(window,start+(drop-start)/12,50);
    QTest::mouseMove(window,drop,50);
    QTest::mouseRelease(window,Qt::LeftButton,Qt::NoModifier,drop,50);
    if(!waitFor([&]{return toLeft?bounds(floating).left()<=32:bounds(floating).right()>=window->width()-32;})||
       !remoteButtons().isEmpty()||menuVisible()){
        qCritical()<<"Floating button drag failed"<<start<<drop<<bounds(floating);return false;
    }
    QTest::qWait(160); // Let the snap animation finish before clicking the button.
    auto openMenu=[&]{
        if(!clickLocal(floating)||!waitFor(menuVisible))return false;
        QTest::qWait(160);
        return true;
    };
    if(!openMenu()||!window->grabWindow().save(directory+QStringLiteral("/fullscreen-menu.png"))||
       !clickLocal(menu->findChild<QQuickItem*>("remoteFloatingControlCenter"))||!waitFor(centerOpen)||
       !QMetaObject::invokeMethod(center,"close")||!waitFor([&]{return !center->property("visible").toBool()&&window->isActive();}))return false;
    return openMenu()&&clickLocal(menu->findChild<QQuickItem*>("remoteExitFullscreen"))&&waitFor([&]{
        return window->visibility()==QWindow::Windowed&&!floating->isVisible()&&!menuVisible()&&toolbarReady();
    });
}
bool dragOut(QQuickWindow* window,const QString& screen){
    // Repeater items exist before Row has polished their positions after a merge.
    QTest::qWait(120);
    const auto find=[](auto&& self,QQuickItem* root,const QString& name)->QQuickItem*{
        if(root->objectName()==name)return root;
        for(auto* child:root->childItems())if(auto* found=self(self,child,name))return found;
        return nullptr;
    };
    auto* tab=find(find,window->contentItem(),QStringLiteral("remoteDisplayTab-")+screen);if(!tab){qCritical()<<"Missing visual tab"<<screen;return false;}
    const auto start=tab->mapToScene(QPointF(tab->width()/2,tab->height()/2)).toPoint();
    QTest::mousePress(window,Qt::LeftButton,Qt::NoModifier,start);QTest::mouseMove(window,start+QPoint(0,90),100);QTest::mouseRelease(window,Qt::LeftButton,Qt::NoModifier,start+QPoint(0,90));return true;
}
}

// The only sampled pixels are within temporary, known-colour fixtures. No desktop frame is saved.
bool verifyLiveDisplayGroups(QObject* item, const QVariantList& displays) {
    auto* workspace=item->findChild<RemoteWorkspace*>("workbenchRemoteWorkspace");
    auto* session=item->findChild<RemoteSession*>("workbenchRemoteSession");
    if (!workspace || !session || session->controlMode() || displays.size()!=2 || workspace->groups().size()!=1) return false;
    auto marker = [&](DisplayGroup* group) {
        auto* window = windowFor(group);
        auto* video = window ? window->findChild<RemoteVideoItem*>("remoteVideoInput") : nullptr;
        if (!video || !window->isVisible() || video->controlling()) return false;
        for (const auto& display:displays) {
            const auto screen=display.toMap();
            if (screen.value("id").toString()!=group->selected()) continue;
            const QSize size(screen.value("width").toInt(),screen.value("height").toInt());
            if (video->sourceCrop().size()!=size) return false;
            const auto rect = video->property("contentRect").toRectF();
            if (rect.isEmpty()) return false;
            const auto point = video->mapToScene(rect.topLeft()+QPointF(150.*rect.width()/size.width(),120.*rect.height()/size.height()));
            const auto image = window->grabWindow();
            if (image.isNull()) return false;
            const QColor color = image.pixelColor(qRound(point.x()*image.width()/window->width()),
                                                  qRound(point.y()*image.height()/window->height()));
            const bool primary = screen.value("x").toInt()==0 && screen.value("y").toInt()==0;
            const bool matched = primary ? color.blue()>135 && color.green()<120 : color.green()>125 && color.blue()<110;
            if (matched) qInfo()<<"Loopback physical marker and crop verified"<<size;
            return matched;
        }
        return false;
    };
    auto* first=groupAt(workspace,0);
    if (!first || first->screens().size()!=2) return false;
    const auto ids=first->screens();
    first->setSelected(ids[0]);
    if (!waitFor([&]{return marker(first);})) return false;
    first->setSelected(ids[1]);
    if (!waitFor([&]{return marker(first);}) || !dragOut(windowFor(first),ids[1]) ||
        !waitFor([&]{return workspace->groups().size()==2;})) return false;
    auto* second=groupAt(workspace,1);
    if (!waitFor([&]{return marker(first) && marker(second);})) return false;
    windowFor(first)->close();
    if (!waitFor([&]{return workspace->groups().size()==1 && second->screens().size()==2;}) ||
        !dragOut(windowFor(second),ids[0]) || !waitFor([&]{return workspace->groups().size()==2;})) return false;
    auto* detached=groupAt(workspace,1);
    if (!waitFor([&]{return marker(detached);})) return false;
    windowFor(detached)->close();
    const bool merged=waitFor([&]{return workspace->groups().size()==1 && second->screens().size()==2;});
    qInfo()<<"Loopback physical both close directions merged"<<merged;
    return merged && session->connected() && !session->controlMode();
}

static bool verifyTextureTransport(RemoteSession* session, RemoteWorkspace* workspace){
    workspace->setDisplays({QVariantMap{{"id","one"},{"name","Blue"},{"x",-2560},{"y",0},{"width",2560},{"height",1440}},
                            QVariantMap{{"id","two"},{"name","Green"},{"x",0},{"y",0},{"width",2560},{"height",1440}}});
    auto* group=groupAt(workspace,0);
    auto* main=windowFor(group);
    if(!waitFor([&]{return session->frames()->textureFrame() && colorIs(main,false);}))return false;
    workspace->detach(group->id(),"two",60,60);
    auto* second=windowFor(groupAt(workspace,1));
    if(!waitFor([&]{return colorIs(main,false) && colorIs(second,true);}))return false;
    auto verify=[&](QQuickWindow* window) {
        auto* video=window->findChild<RemoteVideoItem*>("remoteVideoInput");
        const auto point=video->mapToScene(video->boundingRect().center());
        const auto image=window->grabWindow();
        return image.pixelColor(qRound(point.x()*image.width()/window->width()),qRound(point.y()*image.height()/window->height()));
    };
    // Run the normal GUI event loop to exercise both real swap chains. Count
    // frame signals, never read back an entire image on every frame.
    const int soak=qBound(0,qEnvironmentVariableIntValue("JRC_WORKBENCH_SOAK_MS"),120000);
    if(soak>=3000){
        QSignalSpy left(main,&QQuickWindow::frameSwapped),right(second,&QQuickWindow::frameSwapped);
        const auto before=session->frames()->receivedFrames();
        QElapsedTimer clock;
        QEventLoop loop;
        clock.start();
        QTimer::singleShot(soak,Qt::PreciseTimer,&loop,&QEventLoop::quit);
        loop.exec();
        const double seconds=clock.nsecsElapsed()/1e9;
        const double delivery=(session->frames()->receivedFrames()-before)/seconds;
        qInfo()<<"Split QA: GPU sustained seconds, shared delivery FPS, window swaps per second"
               <<seconds<<delivery<<left.count()/seconds<<right.count()/seconds;
        if(delivery<55 || left.count()/seconds<55 || right.count()/seconds<55)return false;
    }
    const auto blue=verify(main),green=verify(second);
    if(!session->frames()->textureFrame())return false;
    qInfo()<<"Split QA: GPU two views on separate process PASS"<<blue<<green;
    session->frames()->textureFrame()->store->rejectTextures();
    if(!waitFor([&]{return session->frames()->available() && !session->frames()->textureFrame() &&
                            colorIs(main,false) && colorIs(second,true);}))return false;
    const auto same=[](QColor x,QColor y){return qAbs(x.red()-y.red())<=5 && qAbs(x.green()-y.green())<=5 &&
                                                qAbs(x.blue()-y.blue())<=5;};
    const auto cpuBlue=verify(main),cpuGreen=verify(second);
    qInfo()<<"Split QA: fallback color samples"<<cpuBlue<<cpuGreen;
    const bool full=qEnvironmentVariableIsSet("JRC_WORKBENCH_VERIFY_TEXTURE_FULL");
    // Analytical BT.709 reference for the uniform NV12 patches above.
    if(!same(blue,cpuBlue)||!same(green,cpuGreen)||session->mayControl()||
       !same(blue, full ? QColor(31,76,112) : QColor(19,70,110))||
       !same(green,full ? QColor(45,102,71): QColor(35,100,65)))return false;
    session->stop();
    if(!waitFor([&]{return !session->running() && workspace->groups().isEmpty();}))return false;
    qInfo("Split QA: GPU to shared CPU buffer fallback without disconnect, watch mode and color parity PASS");
    return true;
}

static bool verifyRoutes(RemoteSession* session, RemoteWorkspace* workspace) {
    const auto a=QStringLiteral("18446744073709551615"), b=QStringLiteral("9007199254741011");
    workspace->setDisplays({QVariantMap{{"id","one"},{"name","Left"},{"x",-2560},{"y",0},{"width",2560},{"height",1440},{"screenKey",a}},
                            QVariantMap{{"id","two"},{"name","Right"},{"x",0},{"y",0},{"width",2560},{"height",1440},{"screenKey",b}}});
    auto* group=groupAt(workspace,0);
    auto* main=windowFor(group);
    if (!main) return false;
    const auto active=[&](const QString& key){
        return session->connected() && session->activeScreen()==key && session->frames()->available()
               && session->frames()->frameSize()==QSize(key.isEmpty()?5120:2560,1440);
    };
    if(!waitFor([&]{return active(a) && colorIs(main,false,true);}))return false;
    qInfo("Split QA: one 2560x1440 stream for two advertised screens");
    auto* input=main->findChild<RemoteVideoItem*>("remoteVideoInput");
    if(!input || !input->controlling())return false;
    QSignalSpy launches(session,&RemoteSession::connectionStarted);
    // Rapid selections coalesce. No old pixels should accept input.
    group->setSelected("two");
    if(input->controlling())return false;
    group->setSelected("one");
    QTest::qWait(300);
    if(!active(a)||!launches.isEmpty())return false;
    session->setProtectScreen(true);
    group->setSelected("two");
    QTest::qWait(350);
    if(input->controlling()||!launches.isEmpty())return false;
    session->setProtectScreen(false);
    if(!waitFor([&]{return active(b)&&colorIs(main,true,true)&&input->controlling();}))return false;
    if(windowFor(group)!=main || launches.size()!=1)return false;
    QSignalSpy inputSpy(session,&RemoteSession::verificationInput);
    main->requestActivate();
    QTest::qWait(110);
    QTest::mouseClick(main,Qt::LeftButton,Qt::NoModifier,input->mapToScene(input->boundingRect().center()).toPoint());
    bool mapped=false;
    for (const auto& args:inputSpy) if(args[0].toUInt()==WorkbenchChannel::Pointer && args[1].toInt()>=1270 &&
        args[1].toInt()<=1290 && args[3].toInt()==2560) mapped=true;
    if(!mapped){qCritical()<<"Single screen pointer mapping failed"<<inputSpy;return false;}
    qInfo("Split QA: second 2K screen, privacy gate and local input origin PASS");
    if(!session->setControl(false)||!waitFor([&]{return !session->controlMode();}))return false;
    workspace->detach(group->id(),"one",60,60);
    auto* split=groupAt(workspace,1);
    if(!waitFor([&]{return active({})&&colorIs(main,true)&&colorIs(windowFor(split),false);}))return false;
    if(session->mayControl()||session->controlMode()||launches.size()!=2)return false;
    qInfo("Split QA: two windows share one 5120x1440 stream in watch mode");
    main->close();
    if(!waitFor([&]{return workspace->groups().size()==1 && active(a)&&colorIs(windowFor(split),false,true);}))return false;
    if(session->mayControl()||session->controlMode()||launches.size()!=3||split->screens().size()!=2)return false;
    session->stop();
    if(!waitFor([&]{return !session->running() && workspace->groups().isEmpty();}))return false;
    qInfo("Split QA: merge resumes single stream and preserves watch mode PASS");
    return true;
}

bool checkWorkbenchWindows(QQuickWindow* main,QObject* item,const QString& directory){
    if(!verifyViewBuffers())return false;
    const QJsonObject top{{"id","top"},{"x",0},{"y",-1440},{"width",2560},{"height",1440}};
    const QJsonObject bottom{{"id","bottom"},{"x",0},{"y",0},{"width",2560},{"height",1440}};
    if (StreamPolicy::raster({top,bottom},{2560,1440})!=QSize(2560,2880) ||
        StreamPolicy::raster({top,bottom},{1280,720})!=QSize(1280,1440) ||
        StreamPolicy::raster({top,top},{2560,1440})!=QSize(2560,1440)) return false;
    StreamPolicy::AdaptiveRate rate;
    if (rate.sample(3000,256,15,1) || rate.sample(6000,512,80,30) ||
        rate.sample(9000,768,85,32)!=800 || rate.sample(12000,1024+9,15,2) ||
        rate.sample(15000,1024+9,15,2) || rate.sample(18000,1280+9,15,1)!=520) return false;
    for (int n=6;n<=9;n++) rate.sample(n*3000+3000,n<<8,15,1);
    if (rate.ratio()!=600) return false;
    for (int n=10;n<=30;n++) rate.sample(n*3000+3000,(n<<8)+15,80,30);
    if (rate.ratio()!=200) return false;
    for (int n=31;n<=90;n++) rate.sample(n*3000+3000,n<<8,15,1);
    if (rate.ratio()!=1000) return false;
    qInfo("Adaptive rate: delay, loss, cooldown, duplicate, recovery and bounds PASS");
    auto* session=item->findChild<RemoteSession*>(QStringLiteral("workbenchRemoteSession"));
    auto* workspace=item->findChild<RemoteWorkspace*>(QStringLiteral("workbenchRemoteWorkspace"));if(!session||!workspace)return false;
    if(!session->start(QStringLiteral("synthetic-window-fixture"),true)||!waitFor([&]{return session->connected()&&session->frames()->available()&&workspace->groups().size()==1;}))return false;
    qInfo("Split QA: frame transport ready");
    if(qEnvironmentVariableIsSet("JRC_WORKBENCH_VERIFY_TEXTURE"))return verifyTextureTransport(session, workspace);
    if(qEnvironmentVariableIsSet("JRC_WORKBENCH_VERIFY_ROUTE"))return verifyRoutes(session, workspace);
    QJsonObject conflict=bottom;
    conflict["id"]="overlap";
    conflict["y"]=-1;
    QJsonObject partial=bottom;
    partial.remove("x");
    if (StreamPolicy::displayLayout({top,conflict}).valid() ||
        StreamPolicy::displayLayout({partial}).valid() ||
        StreamPolicy::displayLayout({top,top}).valid()) return false;
    auto* waiting=windowFor(groupAt(workspace,0));
    auto* gated=waiting ? waiting->findChild<RemoteVideoItem*>("remoteVideoInput") : nullptr;
    if(!gated || gated->controlling())return false;
    if(qEnvironmentVariableIsSet("JRC_WORKBENCH_VERIFY_LAYOUT_RETRY")){
        QTest::qWait(3150);
        auto* retry=waiting->findChild<QQuickItem*>("retryDisplayLayout");
        if(!retry||!retry->isVisible()||gated->controlling())return false;
        waiting->grabWindow().save(directory+QStringLiteral("/layout-retry.png"));
        QTest::mouseClick(waiting,Qt::LeftButton,Qt::NoModifier,
            retry->mapToScene(QPointF(retry->width()/2,retry->height()/2)).toPoint());
        if(retry->isVisible()||gated->controlling())return false;
    }
    workspace->setDisplays({QVariantMap{{"id","one"},{"name","Fixture A"},{"x",0},{"y",0},{"width",2560},{"height",1440}},
                           QVariantMap{{"id","two"},{"name","Fixture B"},{"x",2560},{"y",0},{"width",2560},{"height",1440}}});
    workspace->setDisplays({top.toVariantMap(),conflict.toVariantMap()});
    if(workspace->canvasSize()!=QSizeF(5120,1440))return false;
    qInfo("Split QA: no input before layout and invalid layout rejected");
    auto* first=groupAt(workspace,0);auto* firstWindow=windowFor(first);
    if(!waitFor([&]{return firstWindow&&firstWindow->isVisible()&&colorIs(firstWindow,false);})){
        if(firstWindow){firstWindow->grabWindow().save(directory+QStringLiteral("/failed-first.png"));auto* v=firstWindow->findChild<QQuickItem*>(QStringLiteral("remoteVideoOutput"));qCritical()<<"Initial crop failed"<<first->screens()<<first->selected()<<(v?v->property("sourceRect"):QVariant{});}
        return false;
    }
    if(!firstWindow->grabWindow().save(directory+QStringLiteral("/display-tabs.png")))return false;
    qInfo("Split QA: first display cropped");
    if(!checkViewerOverlays(firstWindow,session,directory)){qCritical()<<"Viewer toolbar, stats or fullscreen regression";return false;}
    qInfo("Viewer QA: fullscreen, floating button drag, snap, control center and exit PASS");
    first->setSelected(QStringLiteral("two"));if(!waitFor([&]{return colorIs(firstWindow,true);}))return false;
    qInfo("Split QA: tab switch changed displayed pixels");
    first->setSelected(QStringLiteral("one"));QTest::qWait(100);
    if(!dragOut(firstWindow,QStringLiteral("two"))||!waitFor([&]{return workspace->groups().size()==2;}))return false;
    auto* second=groupAt(workspace,1);auto* secondWindow=windowFor(second);
    qInfo("Split QA: tab drag created second group");
    if(windowFor(first)!=firstWindow||!waitFor([&]{return secondWindow&&colorIs(secondWindow,true)&&colorIs(firstWindow,false);}))return false;
    for(auto* viewer:{firstWindow,secondWindow}){
        auto* source=viewer->findChild<RemoteVideoItem*>("remoteVideoInput");
        if(!source || !source->videoSink() || source->videoSink()->videoFrame().size()!=QSize(2560,1440) ||
           source->videoRect()!=QRect(0,0,2560,1440) || source->frameSize()!=QSize(5120,1440))return false;
    }
    qInfo("PASS separate 2K CPU views of one canvas with original pointer coordinates");
    if(firstWindow==secondWindow || !firstWindow->isTopLevel() || !secondWindow->isTopLevel() ||
       firstWindow->transientParent() || secondWindow->transientParent() ||
       firstWindow->title()==secondWindow->title())return false;
#ifdef Q_OS_WIN
    const auto firstHandle=HWND(firstWindow->winId()), secondHandle=HWND(secondWindow->winId());
    if(firstHandle==secondHandle || GetAncestor(firstHandle,GA_ROOT)!=firstHandle ||
       GetAncestor(secondHandle,GA_ROOT)!=secondHandle || GetWindow(firstHandle,GW_OWNER) ||
       GetWindow(secondHandle,GW_OWNER))return false;
#endif
    if(!firstWindow->grabWindow().save(directory+QStringLiteral("/display-one.png")) ||
       !secondWindow->grabWindow().save(directory+QStringLiteral("/display-two.png")))return false;
    const auto mainBounds=firstWindow->geometry();
    secondWindow->showMinimized();
    if(!waitFor([&]{return secondWindow->visibility()==QWindow::Minimized &&
        firstWindow->visibility()!=QWindow::Minimized && colorIs(firstWindow,false);}))return false;
    secondWindow->showFullScreen();
    if(!waitFor([&]{return secondWindow->visibility()==QWindow::FullScreen &&
            firstWindow->visibility()!=QWindow::FullScreen && colorIs(secondWindow,true);}))return false;
    secondWindow->showNormal();
    if(!waitFor([&]{return secondWindow->visibility()==QWindow::Windowed &&
            firstWindow->geometry()==mainBounds && colorIs(secondWindow,true);}))return false;
    qInfo("PASS distinct unowned top-level windows, labels and independent minimize/fullscreen");
    // Native item coordinates must be translated to the right-hand part of the ONE shared stream.
    QList<WorkbenchChannel::Input> sent;
    auto capture=QObject::connect(session,&RemoteSession::verificationInput,main,[&](quint32 type,qint32 a,qint32 b,qint32 c,qint32 d){sent.append({type,a,b,c,d});});
    secondWindow->requestActivate();QTest::qWait(150);
    auto* video=secondWindow->findChild<QQuickItem*>(QStringLiteral("remoteVideoInput"));if(!video)return false;
    const auto center=video->mapToScene(QPointF(video->width()/2,video->height()/2)).toPoint();
    QTest::mouseClick(secondWindow,Qt::LeftButton,Qt::NoModifier,center);
    auto* area=video->findChild<QQuickItem*>("remoteCursorArea");
    auto* inputVideo=qobject_cast<RemoteVideoItem*>(video);
    if(!area || !inputVideo || !waitFor([&]{return area->isVisible() && inputVideo->routeSystemKeys();})) {
        qCritical()<<"Foreground input unavailable"<<video->hasActiveFocus()<<video->property("routeSystemKeys"); return false;
    }
    if (QRectF(area->position(),area->size()) != inputVideo->contentRect()) return false;
    QTest::mouseMove(secondWindow,center+QPoint(6,4));
    QTest::qWait(50);
    if (secondWindow->cursor().shape()!=Qt::BlankCursor) {
        qCritical()<<"Remote cursor visible over video"<<secondWindow->cursor().shape();return false;
    }
    QTest::mouseMove(secondWindow,QPoint(8,12));
    QTest::qWait(50);
    if (secondWindow->cursor().shape()==Qt::BlankCursor) {
        qCritical()<<"Local cursor missing over toolbar";return false;
    }
    // Pointer routing across the two real windows must not steal native focus.
    auto* firstVideo=firstWindow->findChild<RemoteVideoItem*>("remoteVideoInput");
    if (!firstVideo) return false;
    const auto firstCenter=firstVideo->mapToScene(firstVideo->contentRect().center()).toPoint();
    const auto beforeMove=sent.size();
    QTest::mouseMove(firstWindow,firstCenter);
    QTest::mouseMove(firstWindow,firstCenter+QPoint(4,4));
    auto movedTo=[&](int begin,bool right){
        return std::any_of(sent.cbegin()+begin,sent.cend(),[=](auto e){
            return e.type==WorkbenchChannel::Pointer && e.c==5120 && (e.a>=2560)==right;
        });
    };
    if(!waitFor([&]{return movedTo(beforeMove,false);})) {
        qCritical()<<"No pointer delivery to first screen";return false;
    }
    const auto beforeReturn=sent.size();
    QTest::mouseMove(secondWindow,center);
    QTest::mouseMove(secondWindow,center+QPoint(4,4));
    if(!waitFor([&]{return movedTo(beforeReturn,true);}) || !video->hasActiveFocus()) {
        qCritical()<<"No pointer delivery to second screen";return false;
    }
    qInfo("PASS pointer follows both detached video windows without focus changes");
    const auto startKeys=sent.size();
    if(inputVideo->verifySystemKey(0x41,true)|| !inputVideo->verifySystemKey(0x5b,true))return false;
    QTest::keyClick(secondWindow,Qt::Key_S,Qt::ShiftModifier);
    if(!inputVideo->verifySystemKey(0x5b,false))return false;
    QList<int> combo;
    for(const auto& entry:sent.mid(startKeys))if(entry.type==WorkbenchChannel::Key)
        combo.append(entry.b?entry.a:-entry.a);
    if(combo!=QList<int>{0x5b,0x10,0x53,-0x53,-0x10,-0x5b}) {
        qCritical()<<"Unexpected modifier sequence"<<combo; return false;
    }
    for(auto [modifier,key,expected] : {
        std::tuple<int,Qt::Key,int>{VK_LWIN,Qt::Key_D,'D'}, {VK_LWIN,Qt::Key_E,'E'},
        {VK_RWIN,Qt::Key_R,'R'}, {VK_RWIN,Qt::Key_Right,VK_RIGHT},
        {VK_LWIN,Qt::Key_Tab,VK_TAB}, {VK_LMENU,Qt::Key_Tab,VK_TAB},
        {VK_LMENU,Qt::Key_F4,VK_F4}, {VK_LMENU,Qt::Key_Space,VK_SPACE}}) {
        const auto from=sent.size();
        if(!inputVideo->verifySystemKey(modifier,true))return false;
        QTest::keyClick(secondWindow,key);
        if(!inputVideo->verifySystemKey(modifier,false))return false;
        QList<int> keys;
        for(auto e:sent.mid(from))if(e.type==WorkbenchChannel::Key)keys.append(e.b?e.a:-e.a);
        if(keys!=QList<int>{modifier,expected,-expected,-modifier}||!video->hasActiveFocus()){
            qCritical()<<"Shell shortcut routing failed"<<modifier<<expected<<keys;return false;
        }
    }
    if(!inputVideo->verifySystemKey(VK_SNAPSHOT,true)||!inputVideo->verifySystemKey(VK_SNAPSHOT,false))return false;
    QTest::keyClick(secondWindow,Qt::Key_Tab,Qt::ShiftModifier);
    for(auto key:{Qt::Key_A,Qt::Key_Z,Qt::Key_S,Qt::Key_F}) {
        auto from=sent.size();
        QTest::keyClick(secondWindow,key,Qt::ControlModifier);
        if(!video->hasActiveFocus() || !std::any_of(sent.cbegin()+from,sent.cend(),[key](auto e){
            return e.type==WorkbenchChannel::Key && e.a==int(key) && e.b && (e.c&2);
        }))return false;
    }
    qInfo("PASS Win D/E/R/arrow/Tab, Alt Tab/F4/Space, Print Screen, Shift Tab, Ctrl A/Z/S/F");
    if(!inputVideo->verifySystemKey(0x5c,true))return false;
    video->setFocus(false);
    if(area->isVisible()||inputVideo->routeSystemKeys()||sent.last().type!=WorkbenchChannel::ReleaseInput)return false;
    video->forceActiveFocus();
    qInfo("PASS foreground Win Shift S ordering, remote cursor bounds and focus release");
    {
        QShortcut localPaste(QKeySequence(QStringLiteral("Ctrl+V")),secondWindow);
        QSignalSpy intercepted(&localPaste,&QShortcut::activated);
        QSignalSpy files(inputVideo,&RemoteVideoItem::pasteFilesRequested);
        for (auto copied : {Qt::Key_C,Qt::Key_X}) {
            const auto from=sent.size();
            QTest::keyClick(secondWindow,copied,Qt::ControlModifier);
            if (!inputVideo->clipboardPeer() || !inputVideo->clipboardPeer()->preferRemotePaste()) return false;
            QTest::keyClick(secondWindow,Qt::Key_V,Qt::ControlModifier);
            QList<int> edits;
            for(auto e:sent.mid(from)) if(e.type==WorkbenchChannel::Key && e.a!=VK_CONTROL){
                if (e.b && !(e.c&2)) return false;
                edits.append(e.b?e.a:-e.a);
            }
            if(edits!=QList<int>{int(copied),-int(copied),'V',-'V'} || !files.isEmpty() ||
                    !intercepted.isEmpty() || !video->hasActiveFocus()) {
                qCritical()<<"Remote copy/cut and paste shortcut routing failed"<<edits;return false;
            }
        }
        qInfo("PASS same desktop Ctrl+C/X and Ctrl+V with competing local shortcut");
    }
    const bool routed=std::any_of(sent.begin(),sent.end(),[](auto event){return event.type==WorkbenchChannel::Pointer&&event.a>=2560&&event.c==5120&&event.d==1440;});
    if(!routed)return false;
    qInfo("Split QA: input coordinates mapped");
    QTest::qWait(1500);
    QElapsedTimer delivery;delivery.start();const auto before=session->frames()->receivedFrames();
    QTest::qWait(qBound(3000,qEnvironmentVariableIntValue("JRC_WORKBENCH_SOAK_MS"),300000));const double sustained=(session->frames()->receivedFrames()-before)*1000.0/delivery.elapsed();
    qInfo()<<"Synthetic two-window 2K sustained decoded-frame delivery"<<sustained;
    if(sustained<55)return false;
    // Closing either side must reattach its tabs while keeping the other QWindow and session alive.
    firstWindow->close();if(!waitFor([&]{return workspace->groups().size()==1&&second->screens().size()==2;}))return false;
    if(!waitFor([&]{return colorIs(secondWindow,true);}) ||
        !secondWindow->grabWindow().save(directory+QStringLiteral("/display-merged.png")))return false;
    qInfo("Split QA: closing original window merged tabs into second");
    if(windowFor(second)!=secondWindow||!session->running()||second->selected()!=QStringLiteral("two"))return false;
    for(int repeat=0;repeat<3;++repeat){
        if(!dragOut(secondWindow,QStringLiteral("one"))||!waitFor([&]{return workspace->groups().size()==2;}))return false;
        qInfo()<<"Split QA: repeat detach"<<repeat;
        for(const auto& value:workspace->groups()){auto* g=value.value<DisplayGroup*>();qInfo()<<"Group"<<g->id()<<g->screens()<<g->selected()<<g->window.data();}
        auto* detached=windowFor(groupAt(workspace,1));if(!detached||!waitFor([&]{return colorIs(detached,false);})){
            if(detached){detached->grabWindow().save(directory+QStringLiteral("/failed-detached.png"));auto* input=detached->findChild<RemoteVideoItem*>(QStringLiteral("remoteVideoInput"));qCritical()<<"Detached crop failed"<<groupAt(workspace,1)->selected()<<(input?input->sourceCrop():QRect{})<<session->frames()->receivedFrames();}
            return false;
        }
        detached->close();if(!waitFor([&]{return workspace->groups().size()==1&&second->screens().size()==2;}))return false;
        qInfo()<<"Split QA: repeat merge"<<repeat;
    }
    if(!session->setControl(false)||session->mayControl()||session->requestPrivacy(true)||
       !waitFor([&]{return !session->controlMode();}))return false;
    if(area->isVisible()||inputVideo->routeSystemKeys())return false;
    QSignalSpy watchPrivacy(session,&RemoteSession::verificationPrivacyRequest);
    QTest::keyClick(secondWindow,Qt::Key_F7);
    if(!watchPrivacy.isEmpty() || session->requestPrivacy(false))return false;
    qInfo("Split QA: watch mode acknowledged");
    sent.clear();QTest::keyClick(secondWindow,Qt::Key_A);if(!sent.isEmpty())return false;
    if(!session->setControl(true)||!waitFor([&]{return session->controlMode();}))return false;
    if(!session->minimizeWindow()||!waitFor([&]{return session->minimized();})||!main->isVisible())return false;
    qInfo("Split QA: minimized");
    if(!session->showWindow()||!waitFor([&]{return !session->minimized()&&secondWindow->isVisible();}))return false;
    if(!waitFor([&]{return session->frames()->receivedFps()>45;}))return false;
    qInfo()<<"Synthetic shared 5120x1440 frame delivery FPS"<<session->frames()->receivedFps();
    QObject::disconnect(capture);
    auto* centerPopup=secondWindow->findChild<QObject*>(QStringLiteral("remoteControlCenter"));
    auto* applyQuality=secondWindow->findChild<QObject*>(QStringLiteral("remoteApplyQuality"));
    auto* openQuality=item->findChild<QObject*>("workbenchOpenQuality");
    auto* appearance=item->findChild<QObject*>("workbenchAppearance");
    if (!openQuality || !appearance) return false;
    QGuiApplication::styleHints()->setColorScheme(Qt::ColorScheme::Light);
    appearance->setProperty("followSystem",true);
    if(!centerPopup||!applyQuality||!QMetaObject::invokeMethod(openQuality,"clicked"))return false;
    QTest::qWait(200);if(!centerPopup->property("visible").toBool())return false;
    auto* popupContent=centerPopup->property("contentItem").value<QQuickItem*>();
    if(popupContent&&popupContent->window())popupContent->window()->grabWindow().save(directory+QStringLiteral("/control-center.png"));
    QSignalSpy restarted(session,&RemoteSession::connectionStarted);
    auto* resolution=secondWindow->findChild<QObject*>("remoteResolution");
    if (!resolution || applyQuality->property("visible").toBool()) return false;
    resolution->setProperty("currentIndex",resolution->property("currentIndex").toInt()==1 ? 2 : 1);
    QTest::qWait(180);
    secondWindow->grabWindow().save(directory+QStringLiteral("/format-change.png"));
    if(!applyQuality->property("visible").toBool()||!restarted.isEmpty())return false;
    if(!QMetaObject::invokeMethod(applyQuality,"clicked")||!waitFor([&]{return !restarted.isEmpty()&&session->connected()&&session->frames()->available();}))return false;
    if(windowFor(second)!=secondWindow||second->screens().size()!=2||second->selected()!=QStringLiteral("two"))return false;
    qInfo("Split QA: quality reconnect preserved window and display tabs");
    secondWindow->close();
    if(!waitFor([&]{return !session->running()&&workspace->groups().isEmpty();})||!main->isVisible())return false;
    if(!session->start(QStringLiteral("synthetic-window-fixture"),false)||!waitFor([&]{return session->connected()&&workspace->groups().size()==1;})||session->controlMode())return false;
    session->stop();if(!waitFor([&]{return !session->running();}))return false;
    // Input ownership: switching to watch/focus loss/disconnect can release every held key/button.
    QList<WorkbenchChannel::Input> output;WorkbenchInputState input([&](auto event){output.append(event);});
    input.accept({WorkbenchChannel::Key,0x11,1,2},true);input.accept({WorkbenchChannel::Button,1,1},true);input.release();
    if(output.size()!=4||output.at(2).b||output.at(3).b)return false;
    input.accept({WorkbenchChannel::Key,0x41,1},false);if(output.size()!=4)return false;
    for(int key:{'C','X','V'}){
        output.clear();
        input.accept({WorkbenchChannel::Key,key,1,2},true);
        input.accept({WorkbenchChannel::Key,key,0,2},true);
        input.release();
        QList<int> chord;
        for(const auto& e:output)chord.append(e.b?e.a:-e.a);
        if(chord!=QList<int>{VK_LCONTROL,key,-key,-VK_LCONTROL})return false;
    }
    for(bool modifiersAlreadyHeld:{false,true}){
        output.clear();
        if(modifiersAlreadyHeld) {
            input.accept({WorkbenchChannel::Key,VK_LCONTROL,1,2},true);
            input.accept({WorkbenchChannel::Key,VK_LSHIFT,1,3},true);
        }
        input.accept({WorkbenchChannel::Key,VK_ESCAPE,1,3},true);
        if(output.size()!=6)return false;
        for(int key:{VK_ESCAPE,VK_LSHIFT,VK_LCONTROL})input.accept({WorkbenchChannel::Key,key,0},true);
        input.release();
        QList<int> chord;
        for(const auto& e:output)chord.append(e.b?e.a:-e.a);
        if(chord!=QList<int>{VK_LCONTROL,VK_LSHIFT,VK_ESCAPE,-VK_ESCAPE,-VK_LSHIFT,-VK_LCONTROL})return false;
    }
    qInfo("PASS missing Ctrl on focus entry and immediate Ctrl+Shift+Esc release");
    WorkbenchChannel overflow;if(!overflow.create(true))return false;
    for(int i=0;i<511;++i)if(!overflow.input({WorkbenchChannel::Key,0x41,1}))return false;
    if(overflow.input({WorkbenchChannel::Key,0x42,1}))return false;
    WorkbenchChannel::Input recovery;if(!overflow.takeInput(recovery)||recovery.type!=WorkbenchChannel::ReleaseInput||overflow.takeInput(recovery))return false;
    qInfo("PASS one-stream display switching, real tab drag, symmetric close/merge, stable surviving windows, input mapping, watch, minimize/restore and reopen");return true;
}
