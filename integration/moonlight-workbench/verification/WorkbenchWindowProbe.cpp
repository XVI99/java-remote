#include "RemoteSession.hpp"
#include "RemoteWorkspace.hpp"
#include "RemoteVideoItem.hpp"
#include "WorkbenchInputState.hpp"
#include <QElapsedTimer>
#include <QGuiApplication>
#include <QQuickItem>
#include <QQuickWindow>
#include <QTest>
#include <QThread>
#include <QSignalSpy>
#include <algorithm>

// One synthetic 2K/60 producer. It never creates a network connection or injects host input.
int runWorkbenchViewerFixture(){
    WorkbenchChannel channel;if(!channel.attach())return 2;
    FrameStore::Layout layout;layout.width=2560;layout.height=1440;layout.format=FrameStore::Bgra;
    layout.planes=1;layout.strides[0]=2560*4;layout.sizes[0]=layout.strides[0]*1440;
    layout.visibleWidth=2560;layout.visibleHeight=1440;layout.colorRange=2;layout.colorSpace=1;
    const auto spec=FrameStore::specification(2560,1440,FrameStore::Bgra);
    auto frames=FrameStore::create(FrameStore::name(channel.key(),spec),layout,layout.sizes[0]);if(!frames)return 3;
    for(int slot=0;slot<FrameStore::SlotCount;++slot){
        auto* pixels=reinterpret_cast<quint32*>(frames->pixels(slot));std::fill_n(pixels,2560*1440,0xff000000u);
        for(int y=360;y<1080;++y){std::fill_n(pixels+y*2560,1280,0xff14466eu);std::fill_n(pixels+y*2560+1280,1280,0xff236441u);}
    }
    channel.setFrameSpecification(spec);
    bool control=qEnvironmentVariable("JRC_WORKBENCH_CONTROL")!=QStringLiteral("0");
    WorkbenchInputState input([](const WorkbenchChannel::Input&){});
    QElapsedTimer clock;clock.start();qint64 nextFrame=0;quint32 counter=0;
    while(clock.elapsed()<60000){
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
bool colorIs(QQuickWindow* window,bool right){
    auto* video=window?window->findChild<QQuickItem*>(QStringLiteral("remoteVideoInput")):nullptr;if(!video)return false;
    const auto image=window->grabWindow();if(image.isNull())return false;
    const auto point=video->mapToScene(QPointF(video->width()/2,video->height()/2));
    const auto color=image.pixelColor(qRound(point.x()*image.width()/window->width()),qRound(point.y()*image.height()/window->height()));
    return right?color.green()>75&&color.red()>25&&color.blue()<90:color.blue()>85&&color.red()<35&&color.green()<90;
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

bool checkWorkbenchWindows(QQuickWindow* main,QObject* item,const QString& directory){
    auto* session=item->findChild<RemoteSession*>(QStringLiteral("workbenchRemoteSession"));
    auto* workspace=item->findChild<RemoteWorkspace*>(QStringLiteral("workbenchRemoteWorkspace"));if(!session||!workspace)return false;
    if(!session->start(QStringLiteral("synthetic-window-fixture"),true)||!waitFor([&]{return session->connected()&&session->frames()->available()&&workspace->groups().size()==1;}))return false;
    qInfo("Split QA: frame transport ready");
    workspace->setDisplays({QVariantMap{{"id","one"},{"name","Fixture A"},{"x",0},{"y",0},{"width",1920},{"height",1080}},
                           QVariantMap{{"id","two"},{"name","Fixture B"},{"x",1920},{"y",0},{"width",1920},{"height",1080}}});
    auto* first=groupAt(workspace,0);auto* firstWindow=windowFor(first);
    if(!waitFor([&]{return firstWindow&&firstWindow->isVisible()&&colorIs(firstWindow,false);})){
        if(firstWindow){firstWindow->grabWindow().save(directory+QStringLiteral("/failed-first.png"));auto* v=firstWindow->findChild<QQuickItem*>(QStringLiteral("remoteVideoOutput"));qCritical()<<"Initial crop failed"<<first->screens()<<first->selected()<<(v?v->property("sourceRect"):QVariant{});}
        return false;
    }
    qInfo("Split QA: first display cropped");
    first->setSelected(QStringLiteral("two"));if(!waitFor([&]{return colorIs(firstWindow,true);}))return false;
    qInfo("Split QA: tab switch changed displayed pixels");
    first->setSelected(QStringLiteral("one"));QTest::qWait(100);
    if(!dragOut(firstWindow,QStringLiteral("two"))||!waitFor([&]{return workspace->groups().size()==2;}))return false;
    auto* second=groupAt(workspace,1);auto* secondWindow=windowFor(second);
    qInfo("Split QA: tab drag created second group");
    if(windowFor(first)!=firstWindow||!waitFor([&]{return secondWindow&&colorIs(secondWindow,true)&&colorIs(firstWindow,false);}))return false;
    firstWindow->grabWindow().save(directory+QStringLiteral("/display-one.png"));secondWindow->grabWindow().save(directory+QStringLiteral("/display-two.png"));
    // Native item coordinates must be translated to the right-hand part of the ONE shared stream.
    QList<WorkbenchChannel::Input> sent;
    auto capture=QObject::connect(session,&RemoteSession::verificationInput,main,[&](quint32 type,qint32 a,qint32 b,qint32 c,qint32 d){sent.append({type,a,b,c,d});});
    secondWindow->requestActivate();QTest::qWait(150);
    auto* video=secondWindow->findChild<QQuickItem*>(QStringLiteral("remoteVideoInput"));if(!video)return false;
    const auto center=video->mapToScene(QPointF(video->width()/2,video->height()/2)).toPoint();
    QTest::mouseClick(secondWindow,Qt::LeftButton,Qt::NoModifier,center);
    QTest::keyPress(secondWindow,Qt::Key_Control);QTest::keyClick(secondWindow,Qt::Key_C,Qt::ControlModifier);
    const bool routed=std::any_of(sent.begin(),sent.end(),[](auto event){return event.type==WorkbenchChannel::Pointer&&event.a>=1280&&event.c==2560&&event.d==1440;});
    if(!routed)return false;
    qInfo("Split QA: input coordinates mapped");
    QTest::qWait(1500);
    QElapsedTimer delivery;delivery.start();const auto before=session->frames()->receivedFrames();
    QTest::qWait(3000);const double sustained=(session->frames()->receivedFrames()-before)*1000.0/delivery.elapsed();
    qInfo()<<"Synthetic two-window 2K sustained decoded-frame delivery"<<sustained;
    if(sustained<55)return false;
    // Closing either side must reattach its tabs while keeping the other QWindow and session alive.
    firstWindow->close();if(!waitFor([&]{return workspace->groups().size()==1&&second->screens().size()==2;}))return false;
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
    if(!session->setControl(false)||!waitFor([&]{return !session->controlMode();}))return false;
    qInfo("Split QA: watch mode acknowledged");
    sent.clear();QTest::keyClick(secondWindow,Qt::Key_A);if(!sent.isEmpty())return false;
    if(!session->setControl(true)||!waitFor([&]{return session->controlMode();}))return false;
    if(!session->minimizeWindow()||!waitFor([&]{return session->minimized();})||!main->isVisible())return false;
    qInfo("Split QA: minimized");
    if(!session->showWindow()||!waitFor([&]{return !session->minimized()&&secondWindow->isVisible();}))return false;
    if(!waitFor([&]{return session->frames()->receivedFps()>45;}))return false;
    qInfo()<<"Synthetic shared 2560x1440 frame delivery FPS"<<session->frames()->receivedFps();
    QObject::disconnect(capture);
    auto* centerPopup=secondWindow->findChild<QObject*>(QStringLiteral("remoteControlCenter"));
    auto* applyQuality=secondWindow->findChild<QObject*>(QStringLiteral("remoteApplyQuality"));
    if(!centerPopup||!applyQuality||!QMetaObject::invokeMethod(centerPopup,"open"))return false;
    QTest::qWait(200);if(!centerPopup->property("visible").toBool())return false;
    auto* popupContent=centerPopup->property("contentItem").value<QQuickItem*>();
    if(popupContent&&popupContent->window())popupContent->window()->grabWindow().save(directory+QStringLiteral("/control-center.png"));
    QSignalSpy restarted(session,&RemoteSession::connectionStarted);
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
    WorkbenchChannel overflow;if(!overflow.create(true))return false;
    for(int i=0;i<511;++i)if(!overflow.input({WorkbenchChannel::Key,0x41,1}))return false;
    if(overflow.input({WorkbenchChannel::Key,0x42,1}))return false;
    WorkbenchChannel::Input recovery;if(!overflow.takeInput(recovery)||recovery.type!=WorkbenchChannel::ReleaseInput||overflow.takeInput(recovery))return false;
    qInfo("PASS one-stream display switching, real tab drag, symmetric close/merge, stable surviving windows, input mapping, watch, minimize/restore and reopen");return true;
}
