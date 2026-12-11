#pragma once

#include "h264_encoder.hpp"
#include "sdp_policy.hpp"
#include "bounded_pacing.hpp"

#include <windows.h>

#include <atomic>
#include <chrono>
#include <mutex>

namespace probe {

using Clock = std::chrono::steady_clock;
struct Stopped {};
struct OutputClosed {};

class Protocol final {
public:
    Protocol();
    std::string waitOffer(Clock::time_point deadline);
    bool cancelled(); // legacy: consume at most one byte
    // After waitOffer returns, no more reads on the desktop sender. Safe to
    // check from a second thread armed after that point (anonymous byte pipe).
    bool stopPending() const noexcept;
    void version2(bool enabled) { version2_ = enabled; }
    struct Rate { std::uint64_t revision; unsigned bitrate; };
    std::optional<Rate> takeRate();
    bool takeKeyframe();
    void write(std::string_view bytes) const;
    void answer(const std::string &sdp) const;

private:
    DWORD readAvailable(char *bytes, DWORD capacity);
    HANDLE input_, output_;
    DWORD type_;
    bool eof_ = false, trailing_ = false;
    bool version2_ = false, controlStopped_ = false, controlKeyframe_ = false;
    std::string controlBytes_;
    std::optional<Rate> rate_;
    std::uint64_t lastRevision_ = 0;
    mutable std::mutex controlMutex_;
    mutable std::mutex writeMutex_;
    void pollControl();
};

struct RtcRuntime final {
    RtcRuntime();
    ~RtcRuntime() noexcept;
    RtcRuntime(const RtcRuntime &) = delete;
    RtcRuntime &operator=(const RtcRuntime &) = delete;
};

struct Answer {
    std::string sdp;
    std::uint16_t port;
};

Answer verifyAnswer(const rtc::Description &answer, const Offer &offer, const std::string &bind);
void installOffer(rtc::PeerConnection &pc, const Offer &offer);

struct VideoTrack {
    std::shared_ptr<rtc::Track> track;
    std::shared_ptr<rtc::RtpPacketizationConfig> rtp;
    std::shared_ptr<std::atomic_bool> keyframeRequested;
    std::shared_ptr<BoundedRtpPacer> pacer; // only desktop path; legacy remains wire-compatible
    bool send(const AccessUnit &unit, unsigned ticksPerFrame = 0) const;
    bool canSendFresh(const AccessUnit &unit, unsigned bitrate,
                      Clock::duration remainingAge = std::chrono::milliseconds(250)) const;
};

VideoTrack addVideoTrack(rtc::PeerConnection &pc, const Offer &offer, std::string_view label, bool paced = false);

} // namespace probe
