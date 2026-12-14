#pragma once
#include <stdbool.h>
#include <stdint.h>

// State lives on the controller's main queue. Wall clock changes must not
// affect coalescing or retry eligibility, so all timestamps are monotonic.
typedef struct {
    int width, height, fps;
} JRLiveSize;

typedef struct {
    uint64_t epoch, serial;
    JRLiveSize actual;
    bool pending, rejected;
    int budgetKbps;
} JRLiveReport;

typedef struct {
    JRLiveReport host;
    JRLiveSize target;
    int preset;
    bool queued;
    uint64_t expecting, expired;
    double due, earliest, deadline;
} JRLiveFormat;

typedef enum {
    JRLiveUnchanged, JRLiveApplied, JRLiveRejected, JRLiveTimeout, JRLiveStale
} JRLiveEvent;

static inline bool JRLiveValid(JRLiveSize size) {
    return size.width >= 128 && size.width <= 8192 && !(size.width % 2) &&
           size.height >= 128 && size.height <= 8192 && !(size.height % 2) &&
           size.width * size.height <= 16777216 &&
           (size.fps == 30 || size.fps == 60 || size.fps == 90 ||
            size.fps == 120 || size.fps == 144);
}

static inline bool JRLiveSame(JRLiveSize a, JRLiveSize b) {
    return a.width == b.width && a.height == b.height && a.fps == b.fps;
}

static inline bool JRLiveEditable(const JRLiveFormat *state) {
    return state->host.epoch && state->host.serial < UINT64_MAX &&
           !state->expecting && !state->host.pending;
}

// Coalesce quick changes to both controls into one encoder transaction.
static inline bool JRLiveQueue(JRLiveFormat *state, JRLiveSize target, int preset, double now) {
    if (!JRLiveEditable(state) || !JRLiveValid(target) ||
        (preset != 720 && preset != 1080 && preset != 1440)) return false;
    state->expired = 0;
    state->target = target;
    state->preset = preset;
    state->queued = !JRLiveSame(state->host.actual, target);
    state->due = now + 0.15;
    return true;
}

static inline bool JRLiveSubmit(JRLiveFormat *state, double now) {
    if (!state->queued || !JRLiveEditable(state) || now < state->due || now < state->earliest)
        return false;
    state->queued = false;
    state->expecting = state->host.serial + 1;
    state->deadline = now + 8.0;
    state->earliest = now + 0.4;
    return true;
}

static inline JRLiveEvent JRLiveExpire(JRLiveFormat *state, double now) {
    if (!state->expecting || now < state->deadline) return JRLiveUnchanged;
    // Stop rapid polling. A later normal status read can still confirm this
    // exact transaction unless the user has explicitly chosen another one.
    state->expired = state->expecting;
    state->expecting = 0;
    return JRLiveTimeout;
}

// A successful POST only reserves a serial. The owner-scoped desktop report
// is authoritative, even when the POST response was lost in transit.
static inline JRLiveEvent JRLiveObserve(JRLiveFormat *state, JRLiveReport report, double now) {
    if (!report.epoch || !JRLiveValid(report.actual) || (report.pending && report.rejected) ||
        (state->host.epoch && state->host.epoch != report.epoch) ||
        report.serial < state->host.serial ||
        (report.serial == state->host.serial && state->host.epoch &&
         !state->host.pending && report.pending)) return JRLiveStale;
    if (state->queued && report.serial != state->host.serial) {
        state->queued = false;
        state->host = report;
        return JRLiveRejected;
    }
    state->host = report;
    uint64_t serial = state->expecting ? state->expecting : state->expired;
    if (!serial) return JRLiveUnchanged;
    if (report.serial < serial || report.pending) return JRLiveExpire(state, now);
    bool matched = report.serial == serial && !report.rejected &&
                   JRLiveSame(report.actual, state->target);
    state->expecting = state->expired = 0;
    return matched ? JRLiveApplied : JRLiveRejected;
}
