// Standalone Qt Core test. No host, stream, display or account required.
#include "../ui/FrameTiming.hpp"
#include "../ui/TextSyncPolicy.hpp"
#include "../ui/LiveFormat.hpp"
#include "../ui/StreamPolicy.hpp"
#include "../ui/WorkbenchChannel.hpp"
#include <QCoreApplication>
#include <cstdio>

#define CHECK(test) do { if (!(test)) { std::fprintf(stderr, "%d: %s\n", __LINE__, #test); return 1; } } while (false)

int main(int argc, char** argv) {
    QCoreApplication app(argc, argv);
    PasteGuard paste;
    paste.begin(23);
    CHECK(!paste.upload(23)); // no implicit pre-session upload
    CHECK(paste.request(23)==PasteGuard::Action::Wait && paste.upload(23));
    paste.cancel(23);
    CHECK(!paste.upload(23));
    paste.reset(23);
    CHECK(paste.request(23)==PasteGuard::Action::Forward);
    CHECK(paste.request(24)==PasteGuard::Action::Wait && paste.pending(24));
    CHECK(!paste.pending(25));
    paste.skipped(24);
    CHECK(!paste.upload(24));
    CHECK(paste.request(24)==PasteGuard::Action::Wait && paste.upload(24));
    paste.remoteCopy(24);
    CHECK(paste.preferRemote(24) && !paste.preferRemote(25));
    CHECK(paste.request(24)==PasteGuard::Action::Forward);
    CHECK(paste.request(25)==PasteGuard::Action::Wait);
    paste.reset(25);
    CHECK(!paste.pending(25) && paste.request(25)==PasteGuard::Action::Forward);

    LiveFormat format;
    QJsonObject report {{"epoch","18446744073709551234"},{"serial","0"},
                        {"width",2560},{"height",1440},{"fps",60},{"pending",false},{"rejected",false}};
    CHECK(!format.queue(720,30,{},{}));
    CHECK(!format.observe(report) && format.status().value("supported").toBool());
    CHECK(!format.queue(720,25,{},{}));
    CHECK(!format.queue(2160,60,{},{}));
    CHECK(!format.queue(1080,60,{},"unknown"));
    CHECK(format.queue(1080,30,{},{}) && format.queue(720,90,{},{},12000));
    const auto command = format.take();
    CHECK(command.value("autoKbps")==12000);
    CHECK(command.value("width")==1280 && command.value("height")==720 && command.value("fps")==90);
    CHECK(!format.observe(report) && format.pending());
    report["pending"]=true; report["serial"]="1";
    CHECK(!format.observe(report) && format.pending());
    CHECK(format.queue(1440,60,{},{}) && format.take().isEmpty());
    report["pending"]=false; report["width"]=1280; report["height"]=720; report["fps"]=90;
    report["budgetKbps"]=12000;
    CHECK(format.observe(report).fps==90 && format.pending());
    CHECK(format.status().value("budgetKbps").toInt()==12000);
    CHECK(format.status().value("height").toInt()==1440);
    report["epoch"]="42";
    CHECK(!format.observe(report) && !format.pending());
    CHECK(format.queue(720,30,{},{}) && !format.take().isEmpty());
    report["serial"]="2"; report["rejected"]=true;
    CHECK(!format.observe(report) && !format.pending());
    CHECK(format.status().value("actualFps")==90);
    report["serial"]="1"; report["fps"]=30;
    CHECK(!format.observe(report) && format.status().value("actualFps")==90);
    FrameTiming pace;
    for (int fps : {24, 30, 60, 90, 120, 144, 240}) {
        pace.reset(fps);
        for (int i = 0; i < 10 * fps; ++i) {
            const qint64 at = qint64(i) * 1000000 / fps;
            CHECK(pace.wait(at) == 0); // no extra latency for an even stream
            pace.displayed(at);
        }
    }
    pace.reset(60);
    auto deliver = [&](qint64 at) {
        const qint64 delay = pace.wait(at);
        pace.displayed(at + delay);
        return delay;
    };
    CHECK(deliver(0) == 0);
    CHECK(deliver(30666) == 0); // late frame
    const auto firstWait = pace.wait(33333);
    CHECK(firstWait > 9000 && firstWait < 10000);
    CHECK(pace.wait(34333) == firstWait - 1000); // duplicate notification
    pace.displayed(33333 + firstWait);
    CHECK(deliver(50000) < 6000);
    CHECK(deliver(66666) <= 2000);
    CHECK(deliver(83333) == 0);
    CHECK(deliver(114000) == 0);
    CHECK(deliver(116666) > 9000); // second catch-up burst
    CHECK(deliver(133333) == 6500);
    for (int i = 9; i < 75; ++i) {
        auto hold = deliver(qint64(i) * 1000000 / 60);
        CHECK(hold <= 6500 && (i < 69 || hold == 0));
    }
    CHECK(deliver(1264000) == 0);
    CHECK(deliver(1266666) > 9000);
    CHECK(deliver(2000000) == 0); // idle desktop or resume
    CHECK(deliver(2016666) == 0);
    pace.reset(0);
    CHECK(deliver(0) == 0 && deliver(100) == 0);
    using StreamPolicy::LiveRate;
    CHECK(!LiveRate::request(0, 32000, true));
    CHECK(!LiveRate::request(32000, 0, true));
    CHECK(!LiveRate::request(32000, 6399, false));
    CHECK(!LiveRate::request(32000, 32001, false));
    CHECK(LiveRate::minimum(32001) == 6401);
    CHECK(LiveRate::request(32000, 6400, false) == 200);
    CHECK(LiveRate::request(32000, 14000, false) == 438);
    CHECK(LiveRate::request(32000, 32000, false) == 1000);
    CHECK(LiveRate::request(80000, 30000, false) == 375);
    CHECK(LiveRate::request(100000, 100000, false) == 1000);

    WorkbenchChannel owner, viewer;
    CHECK(owner.create(true));
    CHECK(!owner.rateLimit());
    CHECK(qputenv("JRC_WORKBENCH_SESSION_KEY", owner.key().toUtf8()));
    CHECK(viewer.attach());
    // Keys must survive IPC exactly, even above JavaScript's safe integer range.
    const auto first = QStringLiteral("18446744073709551615");
    const auto second = QStringLiteral("9007199254741011");
    QJsonObject left{{"id","left"},{"x",-2560},{"y",0},{"width",2560},{"height",1440},{"screenKey",first}};
    QJsonObject right{{"id","right"},{"x",0},{"y",0},{"width",2560},{"height",1440},{"screenKey",second}};
    const QSize native(2560,1440);
    const QJsonArray dual{left,right};
    auto selected = StreamPolicy::plan(dual,native);
    CHECK(selected.size == native && selected.key == first && selected.selectable);
    viewer.setScreen(selected.key, selected.selectable);
    CHECK(owner.canSelectScreen() && owner.activeScreen() == first);
    selected = StreamPolicy::plan(dual,QSize(1920,1080),second);
    CHECK(selected.size == QSize(1920,1080) && selected.key == second);
    auto full = StreamPolicy::plan(dual,native,QStringLiteral("all"));
    CHECK(full.size == QSize(5120,1440) && full.key.isEmpty() && full.selectable);
    viewer.setScreen(full.key,full.selectable);
    CHECK(owner.canSelectScreen() && owner.activeScreen().isEmpty());
    CHECK(!StreamPolicy::plan(dual,native,QStringLiteral("404")).selectable);
    for (const QString& value: QStringList{first,"","0","01","-1","18446744073709551616","1&mode=x"}) {
        right["screenKey"] = value;
        const auto invalid = StreamPolicy::plan({left,right},native);
        CHECK(!invalid.selectable && invalid.key.isEmpty() && invalid.size==full.size);
    }
    right.remove("screenKey");
    CHECK(!StreamPolicy::plan({left,right},native).selectable);
    right["screenKey"] = second;
    right["width"] = 1440;
    right["height"] = 2560;
    CHECK(StreamPolicy::plan({left,right},native,second).size == QSize(1440,2560));
    CHECK(!StreamPolicy::plan({left},native).selectable);
    viewer.setRateLimit(32000);
    CHECK(owner.rateLimit() == 32000);
    CHECK(owner.requestRate(LiveRate::request(owner.rateLimit(), 14000, false)));
    CHECK(owner.send(WorkbenchChannel::Watch));
    CHECK(owner.requestRate(LiveRate::request(owner.rateLimit(), 8000, false)));
    CHECK(viewer.take() == WorkbenchChannel::Watch);

    // The first manual change goes out immediately. A failed send retries.
    LiveRate rate(true);
    CHECK(rate.update(0, viewer.takeRate(), 256 + 9, 15, 2) == 250);
    CHECK(!rate.automatic() && !viewer.takeRate());
    CHECK(rate.update(250, 0, 256 + 9, 15, 2) == 250);
    rate.markSent(250);
    CHECK(!rate.update(1000, 400, 512 + 9, 15, 2));
    CHECK(!rate.update(3250, 500, 768 + 9, 15, 2));
    CHECK(rate.update(3500, 0, 1024 + 9, 15, 2) == 500);
    rate.markSent(3500);
    CHECK(!rate.update(18499, 0, 1280 + 9, 15, 2));
    CHECK(rate.update(18500, 0, 1536 + 9, 15, 2) == 500);
    rate.markSent(18500);

    // Re-enable automatic mode without applying an interval from manual mode.
    const int automatic = LiveRate::request(32000, 40000, true);
    CHECK(!rate.update(19000, automatic, 1536 + 9, 15, 2));
    CHECK(rate.automatic());
    CHECK(rate.update(21750, 0, 1536 + 9, 15, 2) == 1000);
    rate.markSent(21750);
    CHECK(rate.update(25000, 0, 1792 + 9, 15, 2) == 650);
    rate.markSent(25000);
    CHECK(!rate.update(30000, automatic, 1792 + 9, 15, 2));
    CHECK(rate.ratio() == 650);
    LiveRate fixedMonitor(false);
    CHECK(!fixedMonitor.update(3000,0,256,20,2,3000,0,0));
    CHECK(!fixedMonitor.update(4000,0,256,20,2,4200,80,6));
    CHECK(fixedMonitor.congested(4000) && fixedMonitor.ratio()==1000);
    CHECK(fixedMonitor.loss(4000)==0 && fixedMonitor.loss(11000)==-1);
    CHECK(!fixedMonitor.congested(11000));
    viewer.telemetry(25,2,4200,6,80);
    viewer.rateTelemetry(false,0,1000,true);
    CHECK(owner.recovered()==80 && owner.lost()==6 && owner.congested());
    StreamPolicy::AdaptiveRate path;
    for (int i=1; i<=50; ++i) {
        path.sample(i*3000, i<<8, i<=10 ? 15 : 70+i%3, 2);
        CHECK(path.ratio() >= 800);
    }
    CHECK(path.ratio() == 1000);
    int low=1000;
    for (int i=51; i<=75; ++i) {
        path.sample(i*3000, i<<8, 100 + 15*(i-51), 3);
        low = qMin(low,path.ratio());
    }
    CHECK(low>=200 && low<=650 && path.ratio()==low); // growing queue is not a stable path
    for (int i=76; i<=95; ++i) path.sample(i*3000, (i<<8)+5, 180, 25);
    CHECK(path.ratio()==200);
    path.sample(330000,96<<8,80,1);
    CHECK(path.ratio()==200); // resume is not a reason to jump straight to 100%
    for (int i=97; i<=140; ++i) path.sample(330000+(i-96)*3000, i<<8, 80, 1);
    CHECK(path.ratio()==1000);
    CHECK(owner.send(WorkbenchChannel::Close));
    CHECK(!owner.requestRate(automatic));
    CHECK(viewer.take() == WorkbenchChannel::Close);
    std::puts("PASS live format, paste guard, frame pacing, live bitrate limits, shared control, cooldown, retries, manual/auto transitions");
    return 0;
}
