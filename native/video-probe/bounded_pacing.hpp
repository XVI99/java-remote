#pragma once

#include <windows.h>
#include <rtc/rtc.hpp>
#include <algorithm>
#include <atomic>
#include <chrono>
#include <cmath>
#include <cstdint>
#include <functional>
#include <stdexcept>
#include <thread>

namespace probe {
struct SendBudgetError : std::runtime_error { using std::runtime_error::runtime_error; };

// Fixed point-free token bucket uses monotonic integer nanoseconds. No worker,
// callbacks or frames survive send(): one AU in flight, zero queued AUs. Tests
// inject time/wait/gates into the exact production post-packetization handler.
class BoundedRtpPacer final : public rtc::MediaHandler {
public:
    using Time = std::chrono::steady_clock;
    using Now = std::function<Time::time_point()>;
    using Wait = std::function<void(std::chrono::nanoseconds)>;
    static constexpr auto maxAge = std::chrono::milliseconds(300);
    static constexpr std::size_t absoluteBytes = 1024 * 1024, maxPackets = 2048;

    explicit BoundedRtpPacer(unsigned bitrate, Now now = [] { return Time::now(); }, Wait wait = {})
        : now_(std::move(now)), wait_(std::move(wait)) {
        if (!wait_) {
            timer_ = CreateWaitableTimerExW(nullptr, nullptr, CREATE_WAITABLE_TIMER_HIGH_RESOLUTION,
                                            TIMER_MODIFY_STATE | SYNCHRONIZE);
            wait_ = [this](auto delay) {
                LARGE_INTEGER due{};
                due.QuadPart = -std::max<std::int64_t>(1, delay.count() / 100);
                if (timer_ && SetWaitableTimer(timer_, &due, 0, nullptr, nullptr, FALSE))
                    WaitForSingleObject(timer_, 10);
                else std::this_thread::sleep_for(delay);
            };
        }
        configure(bitrate);
    }
    ~BoundedRtpPacer() override { if (timer_) CloseHandle(timer_); }

    void configure(unsigned bitrate) {
        // RTP header/packetization allowance, NOT a claim about UDP/IP/SRTP/Tailscale.
        budgetBps = std::uint64_t(bitrate) * 110 / 100;
        burstBytes = std::max<std::uint64_t>(2400, budgetBps / 8 / 100); // 10ms
        tokens_ = static_cast<double>(burstBytes);
        updated_ = now_();
    }
    void setGate(std::function<bool()> gate) { gate_ = std::move(gate); }
    void cancel() { cancelled_ = true; }
    unsigned currentAgeMs() const {
        const auto start = activeAtNs_.load(std::memory_order_relaxed);
        if (!start) return 0;
        const auto elapsed = std::chrono::duration_cast<std::chrono::nanoseconds>(now_().time_since_epoch()).count() - (start-1);
        return static_cast<unsigned>(std::max<std::int64_t>(0,elapsed/1'000'000));
    }
    bool lastSent = false;
    unsigned lastAgeMs = 0;
    Time::time_point sourceDeadline = Time::time_point::max();
    std::uint64_t budgetBps = 0, burstBytes = 0, sentBytes = 0, sentPackets = 0;
    std::size_t peakAuBytes = 0, peakAuPackets = 0;

    void outgoing(rtc::message_vector &messages, const rtc::message_callback &send) override {
        lastSent = false;
        std::size_t bytes = 0;
        for (const auto &m : messages) {
            if (!m || m->empty() || m->size() > 1200) throw SendBudgetError("Invalid paced packet size");
            bytes += m->size();
        }
        const auto created = now_();
        const auto expires = std::min(created + maxAge, sourceDeadline);
        activeAtNs_.store(std::chrono::duration_cast<std::chrono::nanoseconds>(created.time_since_epoch()).count()+1,
                          std::memory_order_relaxed);
        struct ClearActive { std::atomic<std::int64_t> &value; ~ClearActive() { value=0; } } active{activeAtNs_};
        refill(created);
        const auto capacity = std::min<std::uint64_t>(absoluteBytes, budgetBps * 300 / 8000 + burstBytes);
        if (bytes > capacity || messages.size() > maxPackets ||
            std::max(0.0, static_cast<double>(bytes) - tokens_) * 8 / static_cast<double>(budgetBps) > .300)
            throw SendBudgetError("AU exceeds fixed bitrate/300ms send budget: bytes=" + std::to_string(bytes) +
                                  " cap=" + std::to_string(capacity) + " packets=" + std::to_string(messages.size()));
        peakAuBytes = std::max(peakAuBytes, bytes);
        peakAuPackets = std::max(peakAuPackets, messages.size());
        for (auto &m : messages) {
            for (;;) {
                const auto now = now_();
                if (cancelled_ || !gate_ || !gate_()) throw SendBudgetError("Media gate cancelled");
                if (now > expires) throw SendBudgetError("AU exceeded maximum send age");
                refill(now);
                if (tokens_ >= static_cast<double>(m->size())) break;
                const auto ns = static_cast<std::int64_t>(std::ceil(
                    (static_cast<double>(m->size()) - tokens_) * 8e9 / static_cast<double>(budgetBps)));
                wait_(std::chrono::nanoseconds(std::min<std::int64_t>(ns, 2'000'000)));
            }
            // Final endpoint/STOP/deadline gate immediately before each actual delayed send.
            if (cancelled_ || !gate_()) throw SendBudgetError("Media gate cancelled");
            tokens_ -= static_cast<double>(m->size());
            const auto packetBytes = m->size();
            const bool rtp = m->type != rtc::Message::Control;
            send(std::move(m));
            if (rtp) { sentBytes += packetBytes; ++sentPackets; }
        }
        lastAgeMs = static_cast<unsigned>(std::chrono::duration_cast<std::chrono::milliseconds>(now_() - created).count());
        messages.clear(); // no library queue or trailing unpaced RTP
        lastSent = true;
    }
private:
    void refill(Time::time_point now) {
        tokens_ = std::min(static_cast<double>(burstBytes), tokens_ +
            std::chrono::duration<double>(now - updated_).count() * static_cast<double>(budgetBps) / 8);
        updated_ = now;
    }
    std::atomic<std::int64_t> activeAtNs_{0};
    HANDLE timer_ = nullptr;
    Now now_;
    Wait wait_;
    std::function<bool()> gate_;
    Time::time_point updated_{};
    double tokens_ = 0;
    bool cancelled_ = false;
};

// One feedback-induced IDR/s, at most two in an eight-second recovery window.
// The bounded periodic GOP is independent of untrusted feedback traffic.
class KeyframeLimiter {
public:
    bool accept(std::chrono::steady_clock::time_point now) {
        if (!initialized_ || now - window_ >= std::chrono::seconds(8)) {
            window_ = now; count_ = 0;
        }
        if (count_ >= 2 || (initialized_ && now - last_ < std::chrono::seconds(1))) return false;
        initialized_ = true; last_ = now; ++count_; return true;
    }
private:
    bool initialized_ = false;
    unsigned count_ = 0;
    std::chrono::steady_clock::time_point last_{}, window_{};
};
} // namespace probe
