#pragma once
// Single C policy compiled by the iPad controller and the Qt workbench.
// One observation per fresh, complete loss interval. The target is in permille
// of the negotiated budget. A static desktop can legitimately have a low FPS.
#include <stdint.h>
#include <stdbool.h>
#define JR_STREAM_RATE_HAS_LINK 1

// Link observations are cumulative RTP counters, not instantaneous percentages.
// Packet repairs and unrecoverable frames have different units.
typedef struct {
    uint32_t packets, repairs, failures;
    double at, activeAt, pressureUntil, warnUntil;
    int priorRtt, rising, trendStart, impaired;
    bool initialized;
} JRLinkWindow;


typedef struct {
    bool automatic;
    int target, lastSent;
    int minimum, floorLoss;
    int baseline, bad, good;
    uint32_t lastReport;
    double changedAt, sentAt, triedAt;
    double sampledAt;
    int stableCount, pathLow, pathHigh;
    bool delayProbed;
    int delayPeak, delayBand;
    bool pathSettled;
    int previousRtt, rising, mild;
    int previousLimit;
    double reducedAt, lastLossAt;
    int probeStart;
    bool probing;
    JRLinkWindow link;
} JRStreamRate;

static inline JRStreamRate JRInitialRate(bool automatic) {
    JRStreamRate rate = {0};
    rate.automatic = automatic;
    rate.target = rate.lastSent = 1000;
    rate.minimum = 200;
    rate.baseline = rate.previousRtt = -1;
    return rate;
}

static inline void JRUseAutomaticRate(JRStreamRate *rate, uint32_t report) {
    // Preserve the transport cooldown, but discard measurements from manual mode.
    JRStreamRate fresh = JRInitialRate(true);
    fresh.minimum = rate->minimum;
    fresh.lastReport = report;
    fresh.lastSent = rate->lastSent;
    fresh.sentAt = rate->sentAt;
    fresh.triedAt = rate->triedAt;
    *rate = fresh;
}

static inline bool JRReduceRate(JRStreamRate *rate, double now, int percent, int floor) {
    if (!rate->automatic || (rate->changedAt && now - rate->changedAt < 5.5)) return false;
    int next = rate->target * percent / 100;
    if (next < floor) next = floor;
    if (next >= rate->target) return false;
    // Keep the lowest recent failed probe in the same neighbourhood. Using
    // the last probe alone ratchets every failed attempt upwards indefinitely.
    // Loss covering an earlier, higher rate can persist in the next report.
    // Preserve some history rather than treating two adjacent cuts as two
    // independent failed probes of a fully drained link.
    if (rate->previousLimit && now - rate->reducedAt < 9 && rate->target < rate->previousLimit &&
        rate->target * 4 >= rate->previousLimit * 3)
        rate->previousLimit = (rate->target + rate->previousLimit) / 2;
    else if (!rate->previousLimit || rate->target < rate->previousLimit ||
        rate->target > rate->previousLimit * 115 / 100 || now - rate->reducedAt >= 45)
        rate->previousLimit = rate->target;
    rate->target = next;
    rate->changedAt = rate->reducedAt = now;
    rate->probing = false;
    rate->bad = rate->good = rate->mild = 0;
    return true;
}

// Confirmed path variation is allowed to jitter inside a bounded band.
// Only an increasing high-water mark can justify another delay-only cut.
static inline bool JRQueued(const JRStreamRate *rate, int rtt) {
    return rate->baseline >= 0 && rtt > rate->baseline + 20 + rate->delayBand;
}

static inline bool JRNewQueue(const JRStreamRate *rate, int rtt) {
    return !rate->delayProbed || rtt >= rate->delayPeak + 45;
}

static inline void JRProbeQueue(JRStreamRate *rate, double now, int rtt, bool gradual) {
    if (!JRNewQueue(rate,rtt)) return;
    const int floor = !rate->delayProbed ? 800 : gradual ? 650 : 400;
    // During recovery the target may already be below the normal path-change
    // floor. If the latest increase fills a queue, unwind just that probe with
    // a small drain margin. Keep the negotiated legacy floor intact.
    if (rate->probing && rate->previousLimit && rate->target < 800 && rtt > rate->baseline + 50) {
        const int rollback = rate->probeStart * 95 / 100;
        if (JRReduceRate(rate,now,88,rollback > 200 ? rollback : 200)) {
            rate->delayPeak = rtt;
            rate->delayProbed = true;
            return;
        }
    }
    if (JRReduceRate(rate,now,80,floor) || rate->target <= floor) {
        rate->delayPeak = rtt;
        rate->delayProbed = true;
    }
}

static inline bool JRLinkUnderPressure(const JRStreamRate *rate, double now) {
    return now < rate->link.warnUntil || now < rate->link.pressureUntil;
}

// One short window for the foreground stream. Slow background transfers
// immediately, but do not lower video quality for one repaired burst.
static inline void JRObserveLink(JRStreamRate *rate, double now, uint32_t video, uint32_t recovered,
                                 uint32_t failed, int rtt, int jitter) {
    JRLinkWindow *link = &rate->link;
    const double elapsed = now - link->at;
    if (link->initialized && elapsed >= 0 && elapsed < 0.95) return;
    const uint32_t count = video - link->packets;
    const uint32_t fixed = recovered - link->repairs;
    const uint32_t lost = failed - link->failures;
    // Unsigned deltas handle a normal 32-bit wrap. Do not interpret a counter
    // reset, suspension or old session as billions of missing packets.
    if (!link->initialized || elapsed < 0 || elapsed > 4 ||
        count > 2000000 || fixed > 2000000 || lost > 5000) {
        const JRLinkWindow fresh = {0};
        *link = fresh;
        link->initialized = true;
        link->priorRtt = -1;
    } else if (count >= 10 || lost >= 2) {
        const bool valid = rtt >= 0 && rtt <= 10000 && jitter >= 0 && jitter <= 10000;
        const bool rising = valid && link->priorRtt >= 0 && rtt >= link->priorRtt + 5;
        const bool queued = valid && JRQueued(rate,rtt);
        const bool repairs = count >= 100 && fixed >= 4 && (uint64_t)fixed * 100 >= (uint64_t)count * 2;
        const bool heavy = repairs && (uint64_t)fixed * 100 >= (uint64_t)count * 5;
        link->activeAt = now;
        link->rising = rising ? (link->rising < 5 ? link->rising + 1 : 5) : 0;
        // Ignore the initial jump to a different route. Require further
        // growth across the short windows, not a bounded RTT sawtooth.
        if (link->rising <= 1) link->trendStart = rtt;
        const bool growing = queued && link->rising >= 3 && rtt - link->trendStart >= 20 && JRNewQueue(rate,rtt);
        link->priorRtt = valid ? rtt : -1;
        const bool impaired = lost >= 2 || heavy || (repairs && (queued || jitter >= 16)) ||
                              growing;
        link->impaired = impaired ? (link->impaired < 4 ? link->impaired + 1 : 4) : 0;
        if (repairs || lost || (valid && jitter >= 24) || (rising && queued)) link->warnUntil = now + 3.2;
        if (lost >= 5 || link->impaired >= 2) {
            if (lost || repairs) link->pressureUntil = now + 3.2;
            rate->good = 0;
            // Repaired packets alone need headroom, not a fall to the floor.
            if (lost >= 5) JRReduceRate(rate,now,65,200);
            else if (lost >= 2) JRReduceRate(rate,now,80,200);
            else if (growing) JRProbeQueue(rate,now,rtt,false);
            else if (heavy && link->impaired >= 3) JRReduceRate(rate,now,90,700);
        }
    } else {
        // A quiet or static desktop is not a bitrate estimate.
        link->impaired = link->rising = 0;
        link->priorRtt = -1;
    }
    link->at = now;
    link->packets = video;
    link->repairs = recovered;
    link->failures = failed;
}

static inline void JRSampleRate(JRStreamRate *rate, double now, uint32_t report, int rtt, int jitter) {
    if (!rate->automatic || !report || now < rate->sampledAt) return;
    const uint32_t delta = ((report >> 8) - (rate->lastReport >> 8)) & 0xffffff;
    if (rate->lastReport && (!delta || delta >= 0x800000)) return;
    const int loss = report & 255;
    if (loss > 100) return;
    rate->lastReport = report;
    const bool valid = rtt >= 0 && rtt <= 10000 && jitter >= 0 && jitter <= 10000;
    const bool quiet = loss == 0 && valid && now >= rate->link.pressureUntil;
    const bool clean = quiet && jitter < 18;
    const bool gap = rate->sampledAt && now - rate->sampledAt >= 15;
    if (gap || delta > 1) {
        // Streaks must describe adjacent reports, never a stale burst replayed on resume.
        rate->bad = rate->good = rate->mild = rate->rising = rate->stableCount = rate->floorLoss = 0;
        rate->previousRtt = -1;
        rate->lastLossAt = 0;
        if (gap) {
            rate->delayProbed = rate->probing = false;
            rate->previousLimit = 0;
            rate->probeStart = 0;
            rate->baseline = clean ? rtt : -1;
            rate->delayBand = rate->delayPeak = 0;
        }
    }
    const bool recentLoss = rate->lastLossAt > 0 && now - rate->lastLossAt <= 9;
    if (loss >= 2) rate->lastLossAt = now;
    rate->sampledAt = now;
    if (valid && (rate->baseline < 0 || rtt < rate->baseline)) {
        if (rtt < rate->baseline - 20) rate->delayBand = 0;
        rate->baseline = rtt;
    }
    bool above = valid && JRQueued(rate,rtt);
    const bool growing = above && rate->previousRtt >= 0 && rtt >= rate->previousRtt + 2;
    const bool gradual = growing && rtt < rate->previousRtt + 5;
    rate->rising = growing ? (rate->rising < 5 ? rate->rising + 1 : 5) : 0;
    rate->previousRtt = valid ? rtt : -1;
    if (!above && valid) rate->delayProbed = false;

    // A step followed by stable RTT indicates a new path. A steadily growing
    // queue must not be learned as a higher propagation baseline.
    if (quiet && above) {
        int low = rate->stableCount && rate->pathLow < rtt ? rate->pathLow : rtt;
        int high = rate->stableCount && rate->pathHigh > rtt ? rate->pathHigh : rtt;
        const int band = 48;
        if (high - low > band) {
            low = high = rtt;
            rate->stableCount = 0;
        }
        rate->pathLow = low;
        rate->pathHigh = high;
        // A bounded oscillation may contain several rising samples. Wait
        // for a plateau or reversal, never accept a monotone queue.
        if (!rate->stableCount) rate->pathSettled = false;
        else if (!growing) rate->pathSettled = true;
        if (rate->stableCount < 8) ++rate->stableCount;
        if (rate->stableCount >= 4 && rate->pathSettled && (!growing || rate->rising < 2)) {
            rate->baseline = low;
            rate->delayBand = high - low;
            above = false;
            rate->delayProbed = false;
            rate->stableCount = 0;
            rate->good = 3;
        }
    } else rate->stableCount = 0;

    const int threshold = rate->baseline > 70 ? rate->baseline / 2 : 35;
    const bool delay = above && rtt > rate->baseline + threshold;
    const bool queue = above && rate->rising >= 2 && JRNewQueue(rate,rtt);
    const bool poor = loss >= 2 || queue || ((delay || (valid && jitter >= 24 && above)) && !rate->delayProbed);
    const bool clear = quiet && !above && jitter < 40;
    if (loss || poor || (valid && jitter >= 24)) rate->link.warnUntil = now + 3.2;
    rate->bad = poor ? (rate->bad < 2 ? rate->bad + 1 : 2) : 0;
    rate->mild = loss == 1 ? (rate->mild < 3 ? rate->mild + 1 : 3) : 0;
    rate->good = clear ? (rate->good < 4 ? rate->good + 1 : 4) : 0;
    // The normal 20% floor is also the lower wire limit of older hosts.
    // Only a newly negotiated peer may go below it, and only once several
    // fresh loss reports corroborate congestion at the current floor.
    if (rate->minimum == 100 && rate->target <= 200) {
        if (loss && rate->floorLoss < 6) rate->floorLoss += loss >= 2 ? 2 : 1;
        if (!loss && rate->floorLoss) --rate->floorLoss;
    } else rate->floorLoss = 0;
    if (rate->changedAt && now - rate->changedAt < 5.5) return;

    // A large cut can land just above capacity. Loss then becomes intermittent
    // while the queue stays full. Allow a small follow-up on fresh evidence
    // without teaching the controller that a full queue is the new baseline.
    const bool residual = recentLoss && !rate->probing && rate->target < 800 && loss < 2;
    if (delay && rate->previousLimit && rate->target > 200 && (residual || rate->mild >= 2)) {
        JRReduceRate(rate,now,90,200);
    } else if (loss && rate->floorLoss >= 5 && rate->target > 100) {
        if (JRReduceRate(rate,now,loss >= 8 ? 70 : 88,100)) rate->floorLoss = 0;
    } else if (loss >= 8 || rate->bad >= 2) {
        if (!loss && valid) JRProbeQueue(rate,now,rtt,gradual);
        else {
            if (above) {
                rate->delayProbed = true;
                rate->delayPeak = rtt;
            }
            // A second severe report with a full queue warrants faster relief.
            // A single blackout, a failed upward probe or a route change alone
            // never takes the large step.
            const bool persistent = recentLoss && delay && rate->previousLimit && rate->target > 200 && !rate->probing;
            const int percent = persistent && loss >= 25 ? 50 : loss >= 8 ? 65 : 80;
            JRReduceRate(rate,now,percent,200);
        }
    } else if (rate->mild >= 3 || (loss==1 && delay && rate->mild>=2)) {
        JRReduceRate(rate,now,90,above ? 200 : 500);
    } else if (rate->good >= (rate->probing ? 2 : 4) && rate->target < 1000) {
        // First use a small probe. Speed up only on more fresh, clean reports.
        // Slow probing near a recent failed target avoids repeated overshoot.
        const int limit = rate->previousLimit;
        const double sinceCut = now - rate->reducedAt;
        const int increase = !rate->probing ? 80 : limit ? 200 : 180;
        int next = rate->target + increase;
        if (limit && sinceCut < 24 && next > limit*96/100)
            next = limit*96/100;
        else if (limit && sinceCut < 30 && next > limit)
            next = limit + limit / 100;
        // Keep steps small near the last failure, or when even a modest
        // queue persists inside a previously learned jitter band.
        const bool nearLimit = rate->target <= limit*115/100 &&
                               (rate->probing || rate->target <= 500 || rate->target >= limit*82/100);
        if (limit && (nearLimit || rtt > rate->baseline + 12)) {
            const int gentle = rate->target + rate->target / 9;
            if (next > gentle) next = gentle;
        }
        if (next <= rate->target) return;
        rate->probeStart = rate->target;
        rate->target = next > 1000 ? 1000 : next;
        rate->good = 0;
        rate->changedAt = now;
        rate->probing = true;
        rate->floorLoss = 0;
    }
}

static inline bool JRRateDue(const JRStreamRate *rate, double now) {
    if (rate->triedAt && now - rate->triedAt < 0.25) return false;
    if (rate->sentAt && now - rate->sentAt < 3.25) return false;
    return rate->target != rate->lastSent || (rate->sentAt && now - rate->sentAt >= 15);
}
