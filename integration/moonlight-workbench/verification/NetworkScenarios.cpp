// Deterministic Windows/iPad controller regression tests. C++17, no Qt or network.
// All ratios are permille of the negotiated stream budget. Reports carry
// completed 3 s frame-loss intervals, not raw packet drops or desktop FPS.
#include "../../moonlight-ipad/JavaRemoteStreamRate.inc"
#include <algorithm>
#include <cmath>
#include <cstdio>
#include <cstring>
#include <fstream>

namespace {
std::ofstream csv;
int failed = 0;
int scenarios = 0;

struct Trace {
    const char* name;
    JRStreamRate rate = JRInitialRate(true);
    unsigned serial = 0;
    double now = 0;
    int minimum = 1000;
    int sends = 0;
    bool passed = true;
    uint32_t video = 0, recovered = 0, failedFrames = 0;

    explicit Trace(const char* name) : name(name) {}
    ~Trace() {
        ++scenarios;
        if (!passed) ++failed;
        std::printf("%s %-23s min=%4d final=%4d sent=%4d updates=%2d\n",
                    passed ? "PASS" : "FAIL",name,minimum,rate.target,rate.lastSent,sends);
    }
    void check(bool ok, const char* rule, int value) {
        if (ok) return;
        std::printf("     %s: %s (observed %d)\n", name,rule,value);
        passed = false;
    }
    // Model a successful send at each eligible 250 ms tick, including refresh.
    // We can measure controller requests here, not actual encoder throughput.
    void send() {
        if (!JRRateDue(&rate,now)) return;
        check(!sends || now - rate.sentAt >= 3.25, "commands spaced at least 3250 ms",
              int((now - rate.sentAt) * 1000));
        rate.triedAt = rate.sentAt = now;
        rate.lastSent = rate.target;
        ++sends;
    }
    void accept(uint32_t encoded, int rtt, int jitter, int capacity = 0) {
        JRSampleRate(&rate,now,encoded,rtt,jitter);
        check(rate.target >= 200 && rate.target <= 1000, "target within [200,1000]",rate.target);
        minimum = std::min(minimum,rate.target);
        send();
        if (csv.is_open()) {
            csv << name << ',' << now << ',' << (encoded >> 8) << ',' << rtt << ',' << jitter
                << ',' << (encoded & 255) << ',' << capacity << ',' << rate.target << ','
                << rate.lastSent << ',' << sends << ',' << video << ',' << recovered << ','
                << failedFrames << '\n';
        }
    }
    void report(uint32_t encoded, int rtt, int jitter, int seconds = 3, int capacity = 0) {
        for (int tick=1; tick<seconds*4; ++tick) {
            now += 0.25;
            send();
        }
        now += 0.25;
        accept(encoded,rtt,jitter,capacity);
    }
    void sample(int rtt,int jitter,int loss = 0,int seconds = 3,int capacity = 0) {
        report((++serial << 8) | unsigned(loss),rtt,jitter,seconds,capacity);
    }
    void steady(int intervals,int rtt = 16,int jitter = 2,int loss = 0) {
        for (int i=0; i<intervals; ++i) sample(rtt,jitter,loss);
    }
    void warm() { steady(6); }
    void recovery(int required,int deadline) {
        int elapsed = -1;
        for (int s=3; s<=135; s+=3) {
            const int before = rate.target;
            sample(16,2);
            check(rate.target >= before, "clean recovery never decreases",rate.target);
            if (elapsed < 0 && rate.lastSent >= required) elapsed = s;
        }
        std::printf("     %s: recovery to %d permille in %d s (limit %d s)\n",
                    name,required,elapsed,deadline);
        check(elapsed >= 0 && elapsed <= deadline,"recovery deadline in seconds",elapsed);
        check(rate.lastSent == 1000,"fully recovers within 135 s",rate.lastSent);
    }
};

void delayAndPath() {
    {
        Trace t("isolated_jitter");
        for (int i=0; i<60; ++i) {
            if (i%5==4) t.sample(83,38);
            else t.sample(15+i%3,2);
        }
        t.check(t.minimum >= 900,"isolated spikes retain at least 90%",t.minimum);
    }
    {
        Trace t("path_change");
        t.warm();
        for (int i=0; i<15; ++i) t.sample(130+i%4,3);
        t.check(t.minimum >= 800,"clean path change never below 80%",t.minimum);
        t.check(t.rate.lastSent >= 950,"high but steady RTT returns to 95% in 45 s",t.rate.lastSent);
        t.steady(5);
        t.check(t.rate.target == 1000,"lower RTT path restores full budget",t.rate.target);
    }
    {
        Trace t("growing_queue");
        t.warm();
        for (int i=0; i<10; ++i) {
            const int before = t.rate.target;
            t.sample(40+i*20,4);
            t.check(t.rate.target <= before,"never raise while queue grows",t.rate.target);
        }
        t.check(t.rate.lastSent <= 650,"30 s growing RTT, zero loss: reduce to 65% or less",t.rate.lastSent);
        t.recovery(900,60);
    }
    {
        Trace t("mild_path_jitter");
        t.warm();
        for (int i=0; i<30; ++i) t.sample(94+i%4,14);
        t.check(t.minimum >= 800,"stable higher-latency path retains at least 80%",t.minimum);
        t.check(t.rate.lastSent >= 900,"no permanent penalty after 90 s of stable RTT",t.rate.lastSent);
    }
    {
        Trace t("high_path_jitter");
        t.warm();
        // Stable smoothed RTT after a path change, high within-window jitter.
        // No sign of a growing queue or frame loss in the entire 90 seconds.
        for (int i=0; i<30; ++i) t.sample(89+i%4,26+i%3);
        t.check(t.minimum >= 800,"high jitter alone cannot cause a sustained collapse",t.minimum);
        t.check(t.rate.lastSent >= 850,"recover after confirming a stationary RTT",t.rate.lastSent);
#if defined(JR_STREAM_RATE_HAS_LINK) && JR_STREAM_RATE_HAS_LINK
        // A repeating 15 ms sawtooth is bounded, unlike a continuously growing
        // queue. Exercise fast packet telemetry and slower reports together.
        for (int hz : {1,4}) {
            int low = 1000;
            for (int i=0; i<132*hz; ++i) {
                const int second = i/hz;
                const int rtt = second < 12 ? 16 : 85+5*(second%4);
                const int jitter = second < 12 ? 2 : 27;
                t.video += 2000/hz;
                t.now += 1.0/hz;
                if ((i+1)%(3*hz)==0) ++t.serial;
                JRObserveLink(&t.rate,t.now,t.video,0,0,rtt,jitter);
                t.accept(t.serial<<8,rtt,jitter);
                low = std::min(low,t.rate.target);
            }
            t.check(low >= 800,hz == 1 ? "1 s sampling of bounded RTT retains at least 80%" :
                                          "250 ms sampling of bounded RTT retains at least 80%",low);
        }
#endif
    }
    {
        Trace t("slow_queue");
        t.warm();
        // Four consecutive samples fit inside an 8 ms stability band. Over
        // 90 s, however, latency has risen by 60 ms without one flat sample.
        for (int i=1; i<=30; ++i) t.sample(16+2*i,5);
        t.check(t.rate.lastSent <= 800,"slow sustained queue growth warrants a probe",t.rate.lastSent);
        t.check(t.minimum >= 500,"gentle delay drift alone retains at least 50%",t.minimum);
        t.recovery(900,60);
    }
}

void slowDrain() {
    {
        Trace t("intermittent_overflow");
        t.warm();
        t.sample(238,8,12);
        t.sample(238,3,10);
        t.sample(238,3,12);
        t.check(t.rate.target==422,"two cuts reach the near-capacity probe",t.rate.target);
        t.sample(232,3,0);
        t.sample(237,4,1);
        const int drained=t.rate.target;
        t.check(drained<420 && drained>=370,"full queue with isolated losses must drain",drained);
        t.steady(4);
        t.check(t.rate.target>drained,"clean feedback permits another probe",t.rate.target);
        t.sample(100,3);
        t.sample(110,3);
        t.check(t.rate.target<=drained && t.rate.target>=drained*95/100,
                "an unsuccessful probe keeps most of the previous usable rate",t.rate.target);
        t.recovery(900,60);
    }
    {
        Trace t("stale_congestion");
        t.warm();
        t.sample(238,5,50);
        t.sample(238,5,50);
        t.sample(238,5,50);
        t.check(t.rate.target==325,"persistent loss plus a full queue can halve the rate",t.rate.target);
        const int prior=t.rate.target;
        t.serial+=2;
        t.sample(238,5,0,6);
        t.check(t.rate.target==prior,"a gap invalidates the previously full queue",t.rate.target);
        t.recovery(900,60);
    }
    {
        Trace t("loss_after_reroute");
        t.warm();
        t.steady(3,100,4);
        const int prior=t.rate.target;
        t.sample(100,5,50);
        t.check(prior>=800 && t.rate.target>=prior*65/100,
                "a path change must not turn a single burst into persistent loss",t.rate.target);
        t.recovery(900,60);
    }
}

void losses() {
    {
        Trace t("burst");
        t.warm();
        t.sample(90,32,12);
        t.check(t.rate.lastSent <= 800,"react to a severe burst in one report",t.rate.lastSent);
        t.recovery(950,45);
        t.check(t.minimum >= 600,"a single burst retains at least 60%",t.minimum);
    }
    {
        Trace t("minor_loss");
        t.warm();
        t.steady(40,19,4,1);
        t.check(t.rate.lastSent <= 950,"persistent 1% loss merits a small probe",t.rate.lastSent);
        t.check(t.minimum >= 500,"minor loss alone cannot drive budget to floor",t.minimum);
    }
    {
        Trace t("persistent_loss");
        t.warm();
        t.steady(10,62,16,3);
        t.check(t.rate.lastSent <= 450,"3% loss for 30 s cuts to 45% or less",t.rate.lastSent);
        t.steady(10,62,16,3);
        t.check(t.rate.lastSent == 200,"persistent unresolved loss reaches safe floor",t.rate.lastSent);
        t.recovery(900,60);
    }
    {
        Trace t("severe_loss");
        t.warm();
        t.steady(6,130,35,12);
        t.check(t.rate.lastSent <= 300,"severe loss cuts to at most 30% in 18 s",t.rate.lastSent);
        t.steady(6,130,35,12);
        t.check(t.rate.lastSent == 200,"respect the negotiated 20% floor",t.rate.lastSent);
        t.recovery(900,60);
    }
}

void freshness() {
    {
        Trace t("stale_reports");
        t.warm();
        t.sample(120,35,9);
        const int after = t.rate.target;
        for (int i=0; i<12; ++i) t.report((t.serial<<8)|9,150,60);
        t.report(0,150,60);
        t.sample(150,60,255);
        t.steady(5,-1,-1);
        t.check(t.rate.target == after && t.minimum == after,
                "duplicates, zero, invalid or missing telemetry do not adapt",t.rate.target);
    }
    {
        Trace t("out_of_order");
        t.warm();
        t.report(t.serial<<8|15u,200,50);
        t.report((3u<<8)|17,200,50);
        t.report((5u<<8)|23,200,50);
        t.check(t.minimum == 1000,"older severe-loss observations ignored",t.minimum);
    }
    {
        Trace t("serial_wrap");
        t.serial = 0xfffffdu;
        t.steady(2);
        t.report((1u<<8)|12,92,36);
        t.check(t.rate.target <= 800,"fresh loss after 24-bit wrap is honored",t.rate.target);
    }
    {
        Trace t("sleep_resume");
        t.warm();
        t.sample(72,21,3);
        t.sample(72,21,3,90);
        t.check(t.rate.target == 1000,"sleep discards an incomplete loss streak",t.rate.target);
        t.steady(9,131,27,14);
        const int low = t.rate.target;
        // A sleep gap has no sender ticks and a fresh report only at resume.
        t.now += 180;
        t.sample(103,3);
        t.check(t.rate.target == low,"no blind increase on resume",t.rate.target);
        t.steady(45,103,3);
        t.check(t.rate.lastSent == 1000,"new stable path eventually recovers",t.rate.lastSent);
    }
    {
        Trace t("manual_auto");
        t.rate = JRInitialRate(false);
        t.rate.target = 500;
        t.steady(6,130,35,18);
        t.check(t.rate.lastSent == 500,"manual target unchanged under loss",t.rate.lastSent);
        const auto old = (t.serial << 8) | 18u;
        JRUseAutomaticRate(&t.rate,old);
        const int target = t.rate.target;
        t.report(old,130,35);
        t.check(t.rate.target == target,"ignore manual-mode loss after switching",t.rate.target);
    }
}

// Closed-loop stress fixture. Approximate each 3 s interval by the command
// at its start. The bottleneck holds 220 ms of traffic. Overflow is fed back
// as synthetic lost frames. This is not a codec, FEC or packet simulator.
void bottleneck(const char* name,int capacity) {
    Trace t(name);
    t.warm();
    int settledLossIntervals = 0;
    int peakLoss = 0, totalLoss = 0;
    int delivered = 0;
    int firstFit = -1;
    double queued = 0;
    constexpr int warmup = 20, measured = 60;
    for (int i=0; i<warmup+measured; ++i) {
        const int offered = t.rate.lastSent;
        const double load = 3000.0 * offered / capacity;
        const double backlog = std::max(0.0,queued + load - 3000);
        const double overflow = std::max(0.0,backlog - 220);
        const int loss = int(std::ceil(100 * overflow / load));
        const double prior = queued;
        queued = std::min(220.0,backlog);
        const int jitter = 2 + int(std::abs(queued-prior)/7);
        if (i>=warmup) {
            delivered += std::min(offered,capacity);
            if (loss) ++settledLossIntervals;
            peakLoss = std::max(peakLoss,loss);
            totalLoss += loss;
        }
        t.sample(16+int(queued),jitter,loss,3,capacity);
        if (firstFit < 0 && t.rate.lastSent <= capacity) firstFit = (i+1)*3;
    }
    const int used = delivered*100/(capacity*measured);
    std::printf("     %s: fit=%d s, settled utilization=%d%%, loss intervals=%d/%d, mean=%.2f%%, peak=%d%%\n",
                name,firstFit,used,settledLossIntervals,measured,double(totalLoss)/measured,peakLoss);
    t.check(firstFit >= 0 && firstFit <= 24,"respect lower capacity within 24 s",firstFit);
    t.check(used >= 75,"settled utilization at least 75%",used);
    t.check(settledLossIntervals <= measured/5,"loss in no more than 20% of settled windows",settledLossIntervals);
    t.check(peakLoss <= 12,"settled probes do not cause severe overshoot beyond 12% loss",peakLoss);
    t.check(totalLoss <= measured*2,"mean loss no greater than 200 basis points",totalLoss*100/measured);
    t.recovery(900,60);
}

#if defined(JR_STREAM_RATE_HAS_LINK) && JR_STREAM_RATE_HAS_LINK
// Model the real call order. Link counters are cumulative and progress
// independently of the 3 s frame-loss interval. Never count a repeated
// observation as another burst of congestion.
struct Link : Trace {
    int hz;
    unsigned ticks = 0;
    explicit Link(const char* name,int hz = 4) : Trace(name), hz(hz) {}
    void tick(uint32_t packets,uint32_t repaired,uint32_t drops,bool fresh = true) {
        video += packets;
        recovered += repaired;
        failedFrames += drops;
        now += 1.0/hz;
        ++ticks;
        if (fresh && ticks%(3*hz) == 0) ++serial;
        JRObserveLink(&rate,now,video,recovered,failedFrames,16,2);
        accept(serial<<8,16,2);
    }
    // Deterministic 2000 video packets/s, e.g. a busy 2K scene. The rate
    // controller sees only counters. There is no simulated display or codec.
    void stream(int seconds,unsigned repairPercent = 0,unsigned failedPerSecond = 0) {
        for (int i=0; i<seconds*hz; ++i)
            tick(2000/hz,20*repairPercent/hz,i%hz == 0 ? failedPerSecond : 0);
    }
};

void forwardErrorCorrection() {
    {
        Link t("fec_single_burst",1);
        t.stream(12);
        t.stream(1,7);
        t.check(JRLinkUnderPressure(&t.rate,t.now),"slow other traffic on one repair burst",0);
        t.stream(6);
        t.check(!JRLinkUnderPressure(&t.rate,t.now),"clear transient pressure after clean samples",1);
        t.check(t.minimum == 1000,"one isolated repair burst preserves video quality",t.minimum);
    }
    for (int hz : {4,1}) {
        Link t(hz == 4 ? "fec_repaired_250ms" : "fec_repaired_1s",hz);
        t.stream(12);
        t.stream(18,6);
        t.check(t.rate.lastSent <= 900,"6% FEC repair with zero frame loss gets a probe",t.rate.lastSent);
        t.check(t.minimum >= 500,"repair alone does not collapse the budget",t.minimum);
        t.stream(60);
        t.check(t.rate.lastSent >= 900,"repair pressure clears after healthy traffic",t.rate.lastSent);
    }
    {
        Link t("fec_failed_frames");
        t.stream(12);
        t.stream(12,0,4);
        t.check(t.rate.lastSent <= 850,"four unrecoverable frames/s cut at least 15%",t.rate.lastSent);
        t.stream(75);
        t.check(t.rate.lastSent >= 900,"past failures do not permanently bias the target",t.rate.lastSent);
    }
    {
        Link t("fec_tiny_sample",1);
        t.stream(9);
        for (int i=0; i<30; ++i) t.tick(1,1,0);
        t.check(t.minimum == 1000,"tiny samples cannot drive a bitrate reduction",t.minimum);
    }
    {
        Link t("fec_stale");
        t.stream(12);
        t.stream(12,7);
        const int before = t.rate.target;
        for (int i=0; i<120; ++i) t.tick(0,0,0,false);
        t.check(t.rate.target == before,"no repeated penalty or healing on frozen counters",t.rate.target);
        t.now += 180;
        t.tick(90000,9000,120);
        t.check(t.rate.target == before,"discard aggregate FEC accumulated over a sleep gap",t.rate.target);
        t.stream(75);
        t.check(t.rate.lastSent >= 900,"fresh observations after resuming allow recovery",t.rate.lastSent);
    }
    {
        Link t("fec_rollover");
        t.video = UINT32_MAX - 1000;
        t.recovered = UINT32_MAX - 10;
        t.failedFrames = UINT32_MAX;
        // Only one dropped frame in 45 s, with 0.2% repair traffic.
        for (int i=0; i<180; ++i) t.tick(500,1,i==20 ? 1 : 0);
        t.check(t.minimum >= 950,"wrapping counters do not manufacture loss",t.minimum);
        t.stream(15,6);
        t.check(t.rate.lastSent <= 900,"post-wrap repair is still detected",t.rate.lastSent);
    }
    {
        Link t("fec_counter_reset");
        for (int i=0; i<96; ++i) t.tick(500,1,i==12 ? 1 : 0);
        t.video = t.recovered = t.failedFrames = 0;
        t.stream(12);
        t.check(t.minimum >= 950,"session counter reset is not billions of failed frames",t.minimum);
    }
    {
        Link t("fec_manual");
        t.rate = JRInitialRate(false);
        t.rate.target = 500;
        t.stream(24,10,8);
        t.check(t.rate.target == 500 && t.minimum == 500,"manual mode ignores FEC pressure",t.rate.target);
    }
}
#endif
} // namespace

int main(int argc,char** argv) {
    const bool sweep = argc > 1 && std::strcmp(argv[argc-1],"--sweep") == 0;
    if (sweep) --argc;
    if (argc > 2) { std::fputs("Usage: NetworkScenarios [output.csv] [--sweep]\n",stderr); return 2; }
    if (argc == 2) {
        csv.open(argv[1]);
        if (!csv) { std::fputs("Cannot open CSV output\n",stderr); return 2; }
        csv << "scenario,time_s,serial,rtt_ms,jitter_ms,frame_loss_pct,capacity_permille,"
               "target_permille,sent_permille,sends,video_packets,repaired_packets,unrecoverable_frames\n";
    }
    delayAndPath();
    slowDrain();
    losses();
    freshness();
    if (sweep) {
        for (int pct=20; pct<=95; ++pct) {
            char name[32];
            std::snprintf(name,sizeof(name),"limited_%dpct",pct);
            bottleneck(name,pct*10);
        }
    } else {
        bottleneck("limited_60pct",600);
        bottleneck("limited_42pct",420);
        bottleneck("limited_33pct",330);
        bottleneck("limited_25pct",250);
    }
#if defined(JR_STREAM_RATE_HAS_LINK) && JR_STREAM_RATE_HAS_LINK
    forwardErrorCorrection();
#else
    std::puts("SKIP FEC scenarios: JRObserveLink not available in this policy");
#endif
    if (csv.is_open()) {
        csv.close();
        if (!csv) { std::fputs("Cannot finish CSV output\n",stderr); return 2; }
    }
    std::printf("Synthetic network scenarios: %d passed, %d failed\n",scenarios-failed,failed);
    return failed ? 1 : 0;
}
