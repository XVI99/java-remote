// Run as a C11 console test. No UIKit, host, or desktop is required.
#include "../JavaRemoteQuality.h"
#include "../JavaRemoteLiveFormat.h"
#include "../JavaRemoteLink.h"
#include "../JavaRemoteRecovery.h"
#include "../JavaRemoteStreamRate.inc"
#include <assert.h>
#include <stdio.h>

static void liveFormatTest(void) {
    assert(JRManualPermille(8, 40000) == 200 && JRManualPermille(14, 40000) == 350);
    assert(JRManualPermille(14, 20000) == 700 && JRManualPermille(14, 10000) == 1000);
    assert(JRManualPermille(1, 20000) == 200 && JRManualPermille(12, 0) == 1000);
    JRLiveFormat live = {0};
    JRLiveSize full = {2560, 1440, 60}, hd = {1280, 720, 30}, fast = {1280, 720, 120};
    JRLiveReport report = {UINT64_MAX, 0, full, false, false, 0};
    assert(!JRLiveQueue(&live, hd, 720, 0.0)); // old host, no epoch
    assert(JRLiveObserve(&live, report, 0.0) == JRLiveUnchanged);
    assert(!JRLiveQueue(&live, (JRLiveSize){1281,720,60}, 720, 0.0));
    assert(!JRLiveQueue(&live, (JRLiveSize){8192,8192,60}, 720, 0.0));
    assert(!JRLiveQueue(&live, (JRLiveSize){1280,720,61}, 720, 0.0));
    assert(JRLiveQueue(&live, full, 1440, 0.0) && !live.queued);
    assert(JRLiveQueue(&live, (JRLiveSize){1280,720,60}, 720, 0.0));
    assert(JRLiveQueue(&live, hd, 720, 0.1));
    assert(!JRLiveSubmit(&live, 0.2));
    assert(JRLiveSubmit(&live, 0.3) && live.expecting == 1);
    assert(!JRLiveQueue(&live, full, 1440, 0.31));
    assert(JRLiveObserve(&live, report, 0.32) == JRLiveUnchanged && live.expecting);
    report.serial++;
    report.pending = true;
    assert(JRLiveObserve(&live, report, 0.35) == JRLiveUnchanged && live.expecting);
    assert(JRLiveSame(live.host.actual, full));
    report.pending = false;
    report.actual = hd;
    assert(JRLiveObserve(&live, report, 0.39) == JRLiveApplied && !live.expecting);

    assert(JRLiveQueue(&live, fast, 720, 0.4)); // FPS only
    assert(!JRLiveSubmit(&live, 0.65)); // host minimum interval
    assert(JRLiveSubmit(&live, 0.8));
    JRLiveReport other = {42, 2, fast, false, false, 0};
    assert(JRLiveObserve(&live, other, 0.81) == JRLiveStale && live.expecting);
    report.serial++;
    report.actual = fast;
    assert(JRLiveObserve(&live, report, 0.85) == JRLiveApplied);
    other.epoch = report.epoch;
    other.serial = 1;
    assert(JRLiveObserve(&live, other, 0.9) == JRLiveStale);

    assert(JRLiveQueue(&live, full, 1440, 1.1));
    assert(JRLiveSubmit(&live, 1.4));
    report.serial++;
    report.rejected = true;
    assert(JRLiveObserve(&live, report, 1.5) == JRLiveRejected);
    assert(JRLiveSame(live.host.actual, fast) && !live.expecting);
    assert(JRLiveQueue(&live, full, 1440, 2.0) && JRLiveSubmit(&live, 2.3));
    report.serial++;
    report.rejected = false;
    assert(JRLiveObserve(&live, report, 2.6) == JRLiveRejected); // mismatched dimensions
    assert(JRLiveQueue(&live, full, 1440, 3.0) && JRLiveSubmit(&live, 3.3));
    assert(JRLiveExpire(&live, 11.2) == JRLiveUnchanged);
    assert(JRLiveExpire(&live, 11.4) == JRLiveTimeout);
    assert(!JRLiveSubmit(&live, 12.0)); // never retry an ambiguous POST
    report.serial++;
    report.actual = full;
    assert(JRLiveObserve(&live, report, 12.1) == JRLiveApplied && !live.expired);
    assert(JRLiveObserve(&live, report, 12.2) == JRLiveUnchanged);
    assert(JRLiveQueue(&live, hd, 720, 13.0));
    report.serial++;
    assert(JRLiveObserve(&live, report, 13.1) == JRLiveRejected && !live.queued);
    report.serial = UINT64_MAX;
    assert(JRLiveObserve(&live, report, 14.0) == JRLiveUnchanged);
    assert(!JRLiveQueue(&live, full, 1440, 14.1));
    puts("PASS iPad live resolution and FPS, debounce, owner, serial, rejection and timeout");
}

static void congestedQueueTest(void) {
    JRStreamRate rate = JRInitialRate(true);
    JRSampleRate(&rate, 3, 1u<<8, 18, 2);
    JRSampleRate(&rate, 6, (2u<<8)|12u, 238, 12);
    JRSampleRate(&rate, 9, (3u<<8)|10u, 238, 5);
    JRSampleRate(&rate, 12, (4u<<8)|12u, 238, 4);
    assert(rate.target == 422);
    JRSampleRate(&rate, 15, 5u<<8, 232, 2);
    JRSampleRate(&rate, 18, (6u<<8)|1u, 237, 4);
    assert(rate.target < 420 && rate.target >= 370);
    int drained = rate.target;
    for (unsigned i=7; i<=10; ++i) JRSampleRate(&rate, i*3., i<<8, 18, 2);
    assert(rate.target > drained && rate.probing);
    JRSampleRate(&rate, 33, 11u<<8, 100, 3);
    JRSampleRate(&rate, 36, 12u<<8, 110, 3);
    assert(rate.target <= drained && rate.target >= drained*95/100);

    rate = JRInitialRate(true);
    JRSampleRate(&rate, 3, 1u<<8, 18, 2);
    JRSampleRate(&rate, 6, (2u<<8)|55u, 238, 12);
    assert(rate.target == 650);
    JRSampleRate(&rate, 9, (3u<<8)|55u, 238, 6);
    JRSampleRate(&rate, 12, (4u<<8)|55u, 238, 4);
    assert(rate.target == 325);
    puts("PASS persistent loss, residual queue drain and bounded rollback of an unsuccessful probe");
}

int main(void) {
    congestedQueueTest();
    liveFormatTest();
    JRLinkCounters counters = {0};
    uint32_t video, recovered, failed;
    JRLinkBlock(&counters, 120);
    JRLinkRecovered(&counters, 120, 114);
    JRLinkRecovered(&counters, 4, 4);
    JRLinkRecovered(&counters, 3, 4);
    JRLinkFailed(&counters);
    JRLinkFailed(&counters);
    JRLinkSnapshot(&counters, &video, &recovered, &failed);
    assert(video == 120 && recovered == 6 && failed == 2);
    JRLinkReset(&counters);
    JRLinkSnapshot(&counters, &video, &recovered, &failed);
    assert(!video && !recovered && !failed);
    puts("PASS iPad RTP/FEC counters, units, guarded recovery and session reset");
    assert(JRTransportInterrupted(-1) && JRTransportInterrupted(ETIMEDOUT));
    assert(!JRTransportInterrupted(0) && !JRTransportInterrupted(-102) && !JRTransportInterrupted(-103));
    assert(!JRTransportInterrupted(-104) && !JRTransportInterrupted(401));
    assert(JRRecoveryDelay(0) == 1 && JRRecoveryDelay(1) == 3 && JRRecoveryDelay(2) == 6);
    assert(!JRRecoveryDelay(3) && !JRRecoveryDelay(100));
    puts("PASS iPad bounded foreground recovery, terminal error exclusions");
    JRStreamRate linked = JRInitialRate(true);
    JRObserveLink(&linked, 1, 1000, 10, 0, 10, 1);
    JRObserveLink(&linked, 2, 2000, 10, 7, 55, 15);
    assert(JRLinkUnderPressure(&linked, 2) && linked.target < 1000);
    int reduced = linked.target;
    JRObserveLink(&linked, 2.2, 2000, 10, 7, 55, 15);
    assert(linked.target == reduced);
    JRObserveLink(&linked, 8, 0, 0, 0, 15, 1);
    assert(linked.target == reduced && !JRLinkUnderPressure(&linked, 8));
    linked = JRInitialRate(false);
    JRObserveLink(&linked, 1, 0, 0, 0, 10, 1);
    JRObserveLink(&linked, 2, 1000, 10, 8, 60, 20);
    assert(linked.target == 1000 && JRLinkUnderPressure(&linked, 2));
    puts("PASS iPad link pressure, duplicate observations, reset and manual bitrate");
    assert(JRStartingKbps(720, 30, 1280, 720) == 5000);
    assert(JRStartingKbps(1080, 60, 1920, 1080) == 20000);
    assert(JRStartingKbps(1440, 60, 2560, 1440) == 40000);
    assert(JRStartingKbps(1440, 60, 5120, 1440) == 80000);
    assert(JRStartingKbps(1440, 120, 2560, 1440) == 57000);
    assert(JRStartingKbps(1440, 60, 4096, 1152) == 51200);
    assert(JRStartingKbps(1440, 144, 5120, 1440) == 100000);
    assert(JRStartingKbps(0, 0, 0, 0) == 40000);
    JRStreamRate rate = JRInitialRate(false);
    JRSampleRate(&rate, 3, 256 + 12, 10, 1);
    assert(rate.target == 1000);
    rate.target = 400;
    rate.triedAt = 10;
    assert(!JRRateDue(&rate, 10.24));
    assert(JRRateDue(&rate, 10.25));
    rate.sentAt = 11;
    rate.lastSent = rate.target;
    JRUseAutomaticRate(&rate, 512);
    assert(!JRRateDue(&rate, 14.24));
    assert(JRRateDue(&rate, 14.25));
    JRSampleRate(&rate, 15, 512, 15, 2);
    assert(rate.baseline == -1);
    JRSampleRate(&rate, 18, 768, 15, 2);
    JRSampleRate(&rate, 21, 1024 + 12, 40, 10);
    assert(rate.target == 650);
    JRSampleRate(&rate, 24, 1024 + 12, 40, 10);
    assert(rate.target == 650);
    for (int i=5; i<=8; ++i) JRSampleRate(&rate, 3*i+9, (uint32_t)i<<8, 16, 2);
    assert(rate.target == 730);
    rate = JRInitialRate(true);
    for (int i=1; i<=50; ++i) {
        JRSampleRate(&rate, i*3., (uint32_t)i<<8, i<=10 ? 15 : 70+i%3, 2);
        assert(rate.target>=800);
    }
    assert(rate.baseline==70 && rate.target==1000);
    for (int i=51; i<=65; ++i) JRSampleRate(&rate, i*3., ((uint32_t)i<<8)|10, 80, 26);
    assert(rate.target==200);
    puts("PASS iPad presets, route change, persistent loss, manual mode, retry, cooldown and recovery");
    return 0;
}
