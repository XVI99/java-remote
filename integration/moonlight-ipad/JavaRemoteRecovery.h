#pragma once
#include <errno.h>
#include <stdbool.h>

// ENet reports an unexpected transport disconnect as -1. Intentional exits,
// authentication, codec and protected-content errors must stay terminal.
static inline bool JRTransportInterrupted(int error) {
    return error == -1 || error == ETIMEDOUT || error == ECONNRESET || error == ECONNABORTED ||
           error == ENETUNREACH || error == EHOSTUNREACH || error == ENETDOWN || error == EPIPE;
}

// These are HTTPS reachability checks. Only one new stream may be initiated.
static inline unsigned JRRecoveryDelay(unsigned attempt) {
    static const unsigned seconds[] = {1, 3, 6};
    return attempt < sizeof(seconds) / sizeof(seconds[0]) ? seconds[attempt] : 0;
}
