#pragma once
#include <stdatomic.h>
#include <stdint.h>

// The RTP receive thread is the only writer. Keep independent atomic counters
// outside the upstream queue so UI sampling never races its mutable stats.
typedef struct {
    _Atomic uint32_t video, recovered, failed;
} JRLinkCounters;

static inline void JRLinkReset(JRLinkCounters *link) {
    atomic_store_explicit(&link->video, 0, memory_order_relaxed);
    atomic_store_explicit(&link->recovered, 0, memory_order_relaxed);
    atomic_store_explicit(&link->failed, 0, memory_order_relaxed);
}

static inline void JRLinkBlock(JRLinkCounters *link, uint32_t packets) {
    atomic_fetch_add_explicit(&link->video, packets, memory_order_relaxed);
}

static inline void JRLinkRecovered(JRLinkCounters *link, uint32_t needed, uint32_t received) {
    if (needed > received)
        atomic_fetch_add_explicit(&link->recovered, needed - received, memory_order_relaxed);
}

static inline void JRLinkFailed(JRLinkCounters *link) {
    atomic_fetch_add_explicit(&link->failed, 1, memory_order_relaxed);
}

static inline void JRLinkSnapshot(const JRLinkCounters *link, uint32_t *video, uint32_t *recovered, uint32_t *failed) {
    *video = atomic_load_explicit(&link->video, memory_order_relaxed);
    *recovered = atomic_load_explicit(&link->recovered, memory_order_relaxed);
    *failed = atomic_load_explicit(&link->failed, memory_order_relaxed);
}
