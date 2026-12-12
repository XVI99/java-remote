// Live targets use permille of the negotiated total, just like the Windows client.
// Each completed loss report has a unique sequence in its high 24 bits. A static
// desktop can have very low FPS without packet loss, so never adapt based on FPS.
#include <stdint.h>
#include <stdbool.h>

typedef struct {
    bool automatic;
    int target, lastSent;
    int baseline, bad, good;
    uint32_t lastReport;
    double changedAt, sentAt, triedAt;
} JRStreamRate;

static JRStreamRate JRInitialRate(bool automatic) {
    return (JRStreamRate){.automatic = automatic, .target = 1000, .lastSent = 1000, .baseline = -1};
}

static void JRUseAutomaticRate(JRStreamRate *rate, uint32_t report) {
    // Preserve the host cooldown and discard reports collected during manual mode.
    rate->automatic = true;
    rate->lastReport = report;
    rate->baseline = -1;
    rate->bad = rate->good = 0;
    rate->changedAt = 0;
    rate->target = 1000;
}

static void JRSampleRate(JRStreamRate *rate, double now, uint32_t report, int rtt, int jitter) {
    if (!rate->automatic || !report || rate->lastReport == report) return;
    rate->lastReport = report;
    int loss = report & 255;
    if (loss > 100) return;
    if (rtt >= 0 && (rate->baseline < 0 || rtt < rate->baseline)) rate->baseline = rtt;
    int threshold = rate->baseline > 70 ? rate->baseline / 2 : 35;
    bool poor = loss >= 2 || jitter >= 24 || rtt > rate->baseline + threshold;
    bool clear = loss == 0 && rtt >= 0 && jitter >= 0 && jitter < 12 && rtt <= rate->baseline + 20;
    rate->bad = poor ? rate->bad + 1 : 0;
    rate->good = clear ? rate->good + 1 : 0;
    if (rate->changedAt && now - rate->changedAt < 5.5) return;

    int target = rate->target;
    if (loss >= 8 || rate->bad >= 2) target = target * (loss >= 8 ? 65 : 80) / 100;
    else if (rate->good >= 4) target += 80;
    if (target > 1000) target = 1000;
    if (target < 200) target = 200;
    if (target == rate->target) return;
    rate->bad = rate->good = 0;
    rate->target = target;
    rate->changedAt = now;
}

static bool JRRateDue(const JRStreamRate *rate, double now) {
    if (rate->triedAt && now - rate->triedAt < 0.25) return false;
    if (rate->sentAt && now - rate->sentAt < 3.25) return false;
    // No encoder ACK. Refresh changed targets periodically, coalescing slider moves.
    return rate->target != rate->lastSent || (rate->sentAt && now - rate->sentAt >= 15);
}
