#pragma once
#include <math.h>

// Regular colour, calibrated to the desktop client's 16:9 presets. The
// final canvas may include multiple panels or be capped by the codec.
static inline int JRStartingKbps(int requestedHeight, int fps, int width, int height) {
    if (requestedHeight != 720 && requestedHeight != 1080 && requestedHeight != 1440)
        requestedHeight = 1440;
    if (fps <= 0) fps = 60;
    const double base = requestedHeight == 720 ? 10 : requestedHeight == 1080 ? 20 : 40;
    const double multiplier = fps / 60.0;
    const double rate = round(base * (multiplier > 1.0 ? sqrt(multiplier) : multiplier)) * 1000.0;
    const double pixels = (requestedHeight * 16 / 9) * requestedHeight;
    const double factor = width > 0 && height > 0 ? fmax(1., width * (double)height / pixels) : 1.;
    return (int)lround(fmin(100000., fmax(2000., rate * factor)));
}

// A fixed user choice stays in Mbps even if an earlier, automatic encoder
// change finishes late. The host accepts 20–100% of the active budget.
static inline int JRManualPermille(double mbps, int kbps) {
    if (kbps <= 0 || !(mbps > 0)) return 1000;
    return (int)lround(fmin(1000., fmax(200., mbps * 1000000. / kbps)));
}
