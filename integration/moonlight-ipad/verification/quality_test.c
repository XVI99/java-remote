// Run as a C11 console test. No UIKit, host, or desktop is required.
#include "../JavaRemoteQuality.h"
#include "../JavaRemoteStreamRate.inc"
#include <assert.h>
#include <stdio.h>

int main(void) {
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
