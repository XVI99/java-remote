// Deterministic stress model for the shared rate controller. No network calls.
// A tick represents an observer update (1, 2 or 4 Hz). Capacity and offered load
// use permille of the negotiated bitrate. These are model results, not real FPS.
#include "../../moonlight-ipad/JavaRemoteStreamRate.inc"
#include <algorithm>
#include <cmath>
#include <cstdio>
#include <fstream>
#include <random>
#include <string>
#include <vector>

namespace {
struct Outcome {
    double utilization, lossPercent, peakLoss, delay95, fitSeconds, recoverySeconds;
    bool restored;
};

// 18 s healthy, approximately 222 s limited, then 120 s at full capacity.
// Use time spent in the queue as the delay signal. Enforce the buffer depth,
// mark the first 1% as repairable, and account for the remaining frame loss.
// The three workloads represent quiet, variable and periodically bursty senders.
Outcome simulate(int capacity, int bufferMs, int hz, int seed, int workload) {
    std::mt19937 random(seed);
    auto noise = [&](double range) { return (int(random() % 2001) - 1000) * 0.001 * range; };
    JRStreamRate controller = JRInitialRate(true);
    controller.minimum = 100; // New host signalled the emergency range.
    uint32_t packets = 0, repairs = 0, failures = 0, sequence = 0, report = 0;
    int lostInInterval = 0, lost = 0, frames = 0;
    double queue = 0, fractionalFrames = 0, utilized = 0, peak = 0;
    double fit = 999, recovery = 999;
    std::vector<int> delays;
    constexpr int restoredAt = 240;
    for (int tick = 1; tick <= (restoredAt + 120) * hz; ++tick) {
        const double t = double(tick) / hz;
        const bool limited = t >= 18 && t <= restoredAt;
        const bool settled = t >= 75 && t <= restoredAt;
        const double available = limited ? capacity : 1250;
        double offered = controller.lastSent * (1.0 + noise(workload == 1 ? 0.11 : 0.025));
        if (workload == 2 && tick % (5 * hz) == 0) offered *= 1.14;
        const double requestedMs = 1000.0 * offered / available / hz;
        const double backlog = std::max(0.0, queue + requestedMs - 1000.0 / hz);
        const double missed = std::max(0.0, backlog - bufferMs) / requestedMs;
        const double previous = queue;
        queue = std::min(double(bufferMs), backlog);
        const int rtt = std::max(1, int(20 + queue + noise(workload == 1 ? 5 : 2)));
        const int jitter = std::max(0, int(3 + std::abs(queue - previous) / 4 + noise(workload == 1 ? 6 : 2)));
        fractionalFrames += std::max(0.0, missed - 0.01) * 60 / hz;
        const int dropped = int(fractionalFrames);
        fractionalFrames -= dropped;
        const int received = std::max(10, int(2.5 * offered / hz));
        packets += uint32_t(received);
        repairs += uint32_t(received * (std::min(missed, 0.05) + 0.001));
        failures += uint32_t(dropped);
        lostInInterval += dropped;
        if (settled) {
            delays.push_back(rtt - 20);
            lost += dropped;
            frames += 60 / hz;
            utilized += std::min(available, offered * (1.0 - missed)) / available;
        }
        JRObserveLink(&controller, t, packets, repairs, failures, rtt, jitter);
        if (tick % (3 * hz) == 0) {
            const int percent = int(std::ceil(lostInInterval * 100.0 / 180.0));
            if (settled) peak = std::max(peak, double(percent));
            report = (++sequence << 8) | percent;
            lostInInterval = 0;
        }
        JRSampleRate(&controller, t, report, rtt, jitter);
        if (JRRateDue(&controller, t)) {
            controller.lastSent = controller.target;
            controller.sentAt = t;
        }
        if (limited && controller.lastSent <= capacity) fit = std::min(fit, t - 18);
        if (t > restoredAt && controller.lastSent >= 900) recovery = std::min(recovery, t - restoredAt);
    }
    std::sort(delays.begin(), delays.end());
    return {utilized * 100.0 / delays.size(), lost * 100.0 / frames, peak,
            double(delays[delays.size() * 95 / 100]), fit, recovery, controller.lastSent == 1000};
}

// A change in base RTT must not act as an endless congestion signal.
int checkReroutes() {
    int count = 0, failed = 0, worst = 1000, final = 1000;
    for (int hz : {1, 4}) for (int variance : {4, 27})
    for (int amplitude : {8, 15, 24, 32, 38, 44}) for (int period = 4; period <= 13; ++period) {
        auto state = JRInitialRate(true);
        uint32_t packets = 0, report = 0, sequence = 0;
        int minimum = 1000;
        double mean = 0;
        for (int tick = 1; tick <= 180 * hz; ++tick) {
            const double t = double(tick) / hz;
            const int rtt = t <= 15 ? 16 : 85 + amplitude * ((tick - 1) / hz % period) / (period - 1);
            const int jitter = t <= 15 ? 3 : variance;
            packets += 2000 / hz;
            if (tick % (3 * hz) == 0) report = ++sequence << 8;
            JRObserveLink(&state, t, packets, 0, 0, rtt, jitter);
            JRSampleRate(&state, t, report, rtt, jitter);
            if (JRRateDue(&state, t)) {
                state.sentAt = t;
                state.lastSent = state.target;
            }
            minimum = std::min(minimum, state.lastSent);
            if (t > 100) mean += state.lastSent / (80.0 * hz);
        }
        worst = std::min(worst, minimum);
        final = std::min(final, state.lastSent);
        if (minimum < 800 || mean < 849.9 || state.lastSent != 1000) ++failed;
        ++count;
    }
    std::printf("Reroutes without loss: %d/%d, lowest %.1f%%, lowest end %.1f%%\n",
                count - failed, count, worst / 10.0, final / 10.0);
    return failed;
}
}

int main(int argc, char** argv) {
    if (argc < 2 || argc > 3) return 2;
    const std::string series = argc == 3 ? argv[2] : "standard";
    const bool validation = series == "validation";
    const bool narrow = series == "narrow";
    if (!validation && !narrow && series != "standard") return 2;
    // An independent load grid and a second grid just above the negotiated
    // minimum. At exactly the minimum, the sender cannot reserve headroom
    // for bursts. Keep that boundary visible in its own measurement below.
    const std::vector<int> rates = validation ? std::vector<int>{1,2,4} : std::vector<int>{1,4};
    const std::vector<int> buffers = validation ? std::vector<int>{45,130,320,480} : std::vector<int>{60,220,500};
    const int initial = validation ? 205 : narrow ? 105 : 200;
    const int end = validation ? 965 : narrow ? 195 : 950;
    const int step = validation ? 15 : narrow ? 5 : 10;
    const int firstSeed = validation ? 31 : 0, lastSeed = validation ? 38 : 6;
    std::ofstream csv(argv[1]);
    if (!csv) return 2;
    csv << "tick_hz,buffer_ms,workload,capacity_percent,seed,utilization_percent,loss_percent,"
           "peak_interval_loss_percent,p95_delay_ms,first_fit_s,recovery90_s,restored\n";
    int passed = 0, count = 0;
    double usage = 0, loss = 0, peak = 0, fit = 0, recovery = 0, worstRecovery = 0;
    double worstFit = 0, delay = 0;
    for (int hz : rates) for (int buffer : buffers) for (int mode : {0, 1, 2})
    for (int capacity = initial; capacity <= end; capacity += step) for (int seed = firstSeed; seed < lastSeed; ++seed) {
        const auto row = simulate(capacity, buffer, hz, seed, mode);
        ++count;
        usage += row.utilization;
        loss += row.lossPercent;
        peak = std::max(peak, row.peakLoss);
        fit += row.fitSeconds;
        delay += row.delay95;
        worstFit = std::max(worstFit, row.fitSeconds);
        recovery += row.recoverySeconds;
        worstRecovery = std::max(worstRecovery, row.recoverySeconds);
        if (row.restored && row.lossPercent <= 2.0 && row.utilization >= 72.0 &&
            row.recoverySeconds <= 65.0 && row.peakLoss <= 25.0 && row.fitSeconds <= (narrow ? 48.0 : 36.0)) ++passed;
        csv << hz << ',' << buffer << ',' << mode << ',' << capacity/10.0 << ',' << seed << ','
            << row.utilization << ',' << row.lossPercent << ',' << row.peakLoss << ',' << row.delay95 << ','
            << row.fitSeconds << ',' << row.recoverySeconds << ',' << row.restored << '\n';
    }
    csv.close();
    std::printf("%s: %d/%d, settled utilization %.2f%%, loss %.3f%%, peak interval %.0f%%\n"
                "Mean per-run p95 queue delay %.2f ms, mean first fit %.2fs, worst %.2fs, "
                "recovery to 90%% mean %.2fs, worst %.2fs\n",
                series.c_str(), passed, count, usage/count, loss/count, peak, delay/count,
                fit/count, worstFit, recovery/count, worstRecovery);
    const int expected = validation ? 12852 : narrow ? 2052 : 8208;
    if (!csv || count != expected || count != passed) return 1;
    if (narrow) {
        double maxLoss = 0;
        int excess = 0, recovered = 0;
        for (int hz : rates) for (int buffer : buffers) for (int mode : {0,1,2})
        for (int seed = firstSeed; seed < lastSeed; ++seed) {
            const auto row = simulate(100, buffer, hz, seed, mode);
            maxLoss = std::max(maxLoss, row.lossPercent);
            if (row.lossPercent > 2.0) ++excess;
            if (row.restored && row.fitSeconds <= 48.0 && row.recoverySeconds <= 65.0) ++recovered;
        }
        std::printf("At the 10%% hard floor (no headroom): %d/108 restored, %d exceeded 2%% loss, worst %.3f%%\n",
                    recovered, excess, maxLoss);
        return recovered == 108 ? 0 : 1;
    }
    return !validation && checkReroutes() ? 1 : 0;
}
