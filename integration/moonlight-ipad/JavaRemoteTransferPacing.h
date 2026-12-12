#pragma once
#include <stdbool.h>

// Shared between the iPad and Windows clipboard workers.
enum { JRClipChunk = 96 * 1024 };

// Never delay the first chunk or the commit. During congestion reserve
// most of the link for interactive video; the protocol hex-encodes every byte.
static inline unsigned JRClipDelayMs(bool pressure, bool poor, int kbps) {
    if (!pressure && !poor) return 0;
    unsigned share = kbps > 0 ? (unsigned)kbps / (poor ? 8u : 4u) : 0;
    // Leave headroom for HTTP and processing within the host's 15 s lease.
    unsigned ms = share ? 16u * JRClipChunk / share : 6400u;
    return ms < 180 ? 180 : ms > 6400 ? 6400 : ms;
}
