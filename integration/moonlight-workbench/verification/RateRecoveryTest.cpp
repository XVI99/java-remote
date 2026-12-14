// Real Qt process launch, shared memory and metrics signals. The child is a
// synthetic stream producer: no host, sockets, display capture or user settings.
#include "../ui/RemoteSession.hpp"
#include <QGuiApplication>
#include <QEventLoop>
#include <cstdio>

#define CHECK(test) do { if (!(test)) { std::fprintf(stderr,"%d: %s\n",__LINE__,#test); return 1; } } while (false)

namespace {
using namespace StreamPolicy;

int policy() {
    RetryRate history;
    const auto host = QStringLiteral("sample");
    const auto hint = [&](qint64 time) { return history.forLaunch(host,true,true,time); };
    CHECK(hint(1000).isEmpty());
    history.observe(host,32000,200,1000);
    const auto token = hint(2000);
    CHECK(!token.isEmpty() && !token.contains(host));
    CHECK(RetryRate::initial(token,32000,31000) == 200);
    CHECK(RetryRate::initial(token,32000,31001) == 1000);
    CHECK(RetryRate::initial(token,32000,999) == 1000);
    CHECK(RetryRate::initial(token,35200,2000) == 200);
    CHECK(RetryRate::initial(token,35201,2000) == 1000);
    CHECK(RetryRate::initial(token,28799,2000) == 1000);
    CHECK(RetryRate::initial(QStringLiteral("1000,0,200"),32000,1001) == 1000);
    CHECK(RetryRate::initial(QStringLiteral("1000,32000,10"),32000,1001) == 1000);
    CHECK(RetryRate::initial(QStringLiteral("invalid,32000,280"),32000,1001) == 1000);
    CHECK(hint(30000)==token && hint(31001).isEmpty());
    history.observe(host,32000,650,2000);
    CHECK(history.forLaunch(host,false,true,2100).isEmpty() && hint(2200).isEmpty());
    history.observe(host,32000,650,2000);
    CHECK(history.forLaunch(host,true,false,2100).isEmpty());
    history.observe(host,32000,650,2000);
    CHECK(history.forLaunch(QStringLiteral("other"),true,true,2100).isEmpty());
    CHECK(hint(2200).isEmpty());
    history.observe(host,32000,150,2000);
    CHECK(RetryRate::initial(hint(2100),32000,2100) == 150);
    CHECK(LiveRate(true,150,100).ratio()==150 && LiveRate(true,150,200).ratio()==200);
    for (int invalid : {0,99,1000,1001}) {
        history.observe(host,32000,invalid,2000);
        CHECK(hint(2100).isEmpty());
    }

    LiveRate adaptive(true,400);
    CHECK(!adaptive.sentAdaptiveRatio());
    CHECK(adaptive.update(250,0,0,16,2)==400);
    CHECK(adaptive.update(500,0,0,16,2)==400); // first send failed
    CHECK(!adaptive.sentAdaptiveRatio());
    adaptive.markSent(500);
    CHECK(adaptive.sentAdaptiveRatio()==400);
    CHECK(!adaptive.update(1000,0,256+12,50,7));
    CHECK(adaptive.ratio()<400 && adaptive.sentAdaptiveRatio()==400);
    CHECK(adaptive.update(3750,500,256+12,50,7)==500);
    adaptive.markSent(3750);
    CHECK(!adaptive.sentAdaptiveRatio());
    CHECK(!adaptive.update(4000,LiveRate::request(32000,32000,true),256+12,50,7));
    CHECK(!adaptive.sentAdaptiveRatio()); // a successful manual send cannot seed a retry
    CHECK(LiveRate(false,350).ratio()==1000);
    std::puts("PASS retry expiry, identity, budget, manual mode, command cooldown and failed sends");
    return 0;
}

int sampling() {
    for (int hz : {1,4}) {
        LiveRate desktop(true);
        JRStreamRate tablet = JRInitialRate(true);
        quint32 video = UINT32_MAX-4000, report = 0;
        int lowest = 1000;
        for (int i=1; i<=3780*hz; ++i) {
            const quint64 now = quint64(i)*1000/hz;
            const int second = i/hz;
            // One steady hour, a higher-latency route, a queue, then recovery.
            int rtt = 18+(second%3);
            if (second >= 3600 && second < 3630) rtt = 100+second%3;
            if (second >= 3630 && second < 3650) rtt = 100+7*(second-3630);
            if (second >= 3650 && second < 3660) rtt = 240-20*(second-3650);
            video += 2000/hz;
            if (second>=6 && i%(3*hz)==0) report = quint32(second/3-1)<<8;
            const auto next = desktop.update(now,0,report,rtt,3,video,0,0);
            if (next) desktop.markSent(now);
            JRObserveLink(&tablet,now/1000.,video,0,0,rtt,3);
            JRSampleRate(&tablet,now/1000.,report,rtt,3);
            CHECK(desktop.ratio()==tablet.target);
            if (second<3600) CHECK(desktop.ratio()==1000);
            if (second<3630) CHECK(desktop.ratio()>=800);
            lowest = std::min(lowest,desktop.ratio());
        }
        CHECK(lowest<=800 && desktop.ratio()==1000);
        CHECK(!desktop.update(3781000,0,report-256+15,180,50,video,0,0));
        CHECK(desktop.ratio()==1000 && desktop.loss(3781000)==0);
        CHECK(desktop.loss(3787000)==-1);
        std::printf("PASS %d Hz simulated telemetry: one hour stable, route switch, queue low %d, recovery and stale loss\n",
                    hz,lowest);
    }
    return 0;
}

int producer() {
    WorkbenchChannel channel;
    CHECK(channel.attach());
    const int expected = qEnvironmentVariableIntValue("JR_CHECK_EXPECT");
    const int budget = qEnvironmentVariableIntValue("JR_CHECK_BUDGET");
    const bool supported = !qEnvironmentVariableIsSet("JR_CHECK_LEGACY");
    auto rate = workerRate(supported,budget);
    CHECK(rate.ratio()==expected);
    const int first = rate.update(500,0,0,18,2);
    CHECK(first==(expected==1000 ? 0 : expected));
    if (first) rate.markSent(500);
    if (supported) channel.setRateLimit(budget);
    const auto cut = rate.update(6000,0,256+12,70,4,1000);
    if (cut) rate.markSent(6000);
    // Simulate a second, unconfirmed reduction. Only the prior accepted
    // command should be retained, even though the UI shows a lower target.
    rate.update(12000,0,512+12,70,4,2000);
    channel.telemetry(70,4,2000,1,13);
    channel.rateTelemetry(rate.automatic(),rate.loss(12000),rate.ratio(),rate.congested(12000),rate.sentAdaptiveRatio());
    channel.publish(true,false,true,false,false,1);
    QTimer poll;
    QObject::connect(&poll,&QTimer::timeout,[&] {
        if (channel.frameRate()!=60 && !(channel.take() & WorkbenchChannel::Close)) return;
        channel.publish(true,false,true,true,false,2);
        QCoreApplication::exit(0);
    });
    poll.start(10);
    QTimer::singleShot(5000,[]{ QCoreApplication::exit(2); });
    return QCoreApplication::exec();
}

enum class Action { Normal, ChangeBudget, Manual, Legacy };

int run(RemoteSession& session, const QString& id, bool retry, int expected,
        int budget=32000, Action action=Action::Normal) {
    qputenv("JR_CHECK_EXPECT",QByteArray::number(expected));
    qputenv("JR_CHECK_BUDGET",QByteArray::number(budget));
    if (action==Action::Legacy) qputenv("JR_CHECK_LEGACY","1");
    else qunsetenv("JR_CHECK_LEGACY");
    QEventLoop wait;
    bool ok = false, received = false;
    QObject::connect(&session,&RemoteSession::metricsChanged,&wait,[&] {
        if (!session.connected() || received) return;
        const auto metrics = session.metrics();
        if (metrics.value("latency").toInt()!=70 || metrics.value("jitter").toInt()!=4 ||
            metrics.value("packets").toUInt()!=2000 || metrics.value("lost").toUInt()!=1 ||
            metrics.value("recovered").toUInt()!=13 || metrics.value("loss").toInt()!=12 ||
            !metrics.value("congested").toBool()) return;
        if (action==Action::Manual && !session.setLiveBitrate(16000,false)) return;
        if (action==Action::Legacy && session.liveBitrateSupported()) return;
        received = true;
        session.observeVideo(60,action==Action::ChangeBudget ? 48000 : budget);
    });
    QObject::connect(&session,&RemoteSession::sessionEnded,&wait,
        [&](bool rendered,bool interrupted,bool,const QString& error) {
            ok = received && rendered && interrupted && error.isEmpty();
            wait.quit();
        });
    QTimer::singleShot(8000,&wait,&QEventLoop::quit);
    CHECK(session.start(id,true,retry));
    wait.exec();
    CHECK(ok);
    return 0;
}
} // namespace

int main(int argc,char** argv) {
    qputenv("QT_QPA_PLATFORM","offscreen");
    QGuiApplication app(argc,argv);
    if (app.arguments().value(1)==QStringLiteral("stream")) return producer();
    CHECK(!policy());
    CHECK(!sampling());
    RemoteSession session;
    const auto device = QStringLiteral("fixture-device");
    CHECK(session.setProperty("automatic",true));
    CHECK(!run(session,device,false,1000));
    CHECK(!run(session,device,true,650));
    CHECK(!run(session,device,false,1000));
    CHECK(!run(session,QStringLiteral("other-device"),true,1000));
    CHECK(!run(session,device,false,1000));
    session.discardRateHistory();
    CHECK(!run(session,device,true,1000));
    CHECK(!run(session,device,true,1000,64000));
    CHECK(!run(session,device,false,1000,32000,Action::ChangeBudget));
    CHECK(!run(session,device,true,1000,48000));
    CHECK(!run(session,device,false,1000,32000,Action::Manual));
    CHECK(!run(session,device,true,1000));
    CHECK(!run(session,device,true,1000,32000,Action::Legacy));
    CHECK(!run(session,device,true,1000));
    CHECK(session.setProperty("automatic",false));
    CHECK(!run(session,device,true,1000));
    std::puts("PASS 14 offscreen Qt worker launches: IPC metrics, automatic recovery, settings, host and budget changes");
    return 0;
}
