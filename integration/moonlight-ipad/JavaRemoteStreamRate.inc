#pragma once
// Single C policy compiled by the iPad controller and the Qt workbench.
// One observation per fresh, complete loss interval. The target is in permille
// of the negotiated budget. A static desktop can legitimately have a low FPS.
#include <stdint.h>
#include <stdbool.h>

typedef struct {
    bool automatic;
    int target, lastSent;
    int baseline, bad, good;
    uint32_t lastReport;
    double changedAt, sentAt, triedAt;
    double sampledAt;
    int stableCount, pathLow, pathHigh;
    bool delayProbed;
} JRStreamRate;

static inline JRStreamRate JRInitialRate(bool automatic) {
    JRStreamRate rate = {0};
    rate.automatic = automatic;
    rate.target = rate.lastSent = 1000;
    rate.baseline = -1;
    return rate;
}

static inline void JRUseAutomaticRate(JRStreamRate *rate, uint32_t report) {
    // Preserve the transport cooldown, but discard measurements from manual mode.
    JRStreamRate fresh = JRInitialRate(true);
    fresh.lastReport = report;
    fresh.lastSent = rate->lastSent;
    fresh.sentAt = rate->sentAt;
    fresh.triedAt = rate->triedAt;
    *rate = fresh;
}

static inline void JRSampleRate(JRStreamRate *rate, double now, uint32_t report, int rtt, int jitter) {
    if (!rate->automatic || !report || rate->lastReport == report) return;
    rate->lastReport = report;
    const int loss = report & 255;
    if (loss > 100) return;
    const bool clean = loss == 0 && rtt >= 0 && jitter >= 0 && jitter < 12;
    if (rate->sampledAt && now - rate->sampledAt >= 15) {
        // A suspend, a route transition or a long static scene. Never carry a loss
        // streak across the gap, and never raise the budget just because of silence.
        rate->bad = rate->good = rate->stableCount = 0;
        rate->delayProbed = false;
        if (clean) rate->baseline = rtt;
    }
    rate->sampledAt = now;
    if (rtt >= 0 && (rate->baseline < 0 || rtt < rate->baseline)) rate->baseline = rtt;
    const bool above = rtt >= 0 && rtt > rate->baseline + 20;
    if (!above && rtt >= 0) rate->delayProbed = false;

    // A higher, *stable* propagation delay after a route change is not ongoing
    // congestion. Require four low-jitter, loss-free intervals in a bounded band.
    // A growing queue, jitter spike or loss restarts the observation.
    if (clean && above) {
        int low = rate->stableCount && rate->pathLow < rtt ? rate->pathLow : rtt;
        int high = rate->stableCount && rate->pathHigh > rtt ? rate->pathHigh : rtt;
        const int band = low < 80 ? 8 : low > 160 ? 16 : low / 10;
        if (high - low > band) {
            low = high = rtt;
            rate->stableCount = 0;
        }
        rate->pathLow = low;
        rate->pathHigh = high;
        if (++rate->stableCount >= 4) {
            rate->baseline = low;
            rate->delayProbed = false;
            rate->stableCount = 0;
            rate->good = 3; // allow the first small upward probe on this sample
        }
    } else {
        rate->stableCount = 0;
    }

    const int threshold = rate->baseline > 70 ? rate->baseline / 2 : 35;
    const bool congestion = loss >= 2 || jitter >= 24;
    const bool delay = rtt >= 0 && rtt > rate->baseline + threshold;
    const bool poor = congestion || (delay && !rate->delayProbed);
    const bool clear = clean && rtt <= rate->baseline + 20;
    rate->bad = poor ? (rate->bad < 2 ? rate->bad + 1 : 2) : 0;
    rate->good = clear ? (rate->good < 4 ? rate->good + 1 : 4) : 0;
    if (rate->changedAt && now - rate->changedAt < 5.5) return;

    int target = rate->target;
    if (loss >= 8 || rate->bad >= 2) {
        // One diagnostic reduction for delay alone. Persistent real loss/jitter
        // can still drive the budget all the way to its negotiated floor.
        if (delay) rate->delayProbed = true;
        target = target * (loss >= 8 ? 65 : 80) / 100;
    } else if (rate->good >= 4) {
        target += 80;
    }
    if (target > 1000) target = 1000;
    if (target < 200) target = 200;
    if (target == rate->target) return;
    rate->bad = rate->good = 0;
    rate->target = target;
    rate->changedAt = now;
}

static inline bool JRRateDue(const JRStreamRate *rate, double now) {
    if (rate->triedAt && now - rate->triedAt < 0.25) return false;
    if (rate->sentAt && now - rate->sentAt < 3.25) return false;
    return rate->target != rate->lastSent || (rate->sentAt && now - rate->sentAt >= 15);
}
