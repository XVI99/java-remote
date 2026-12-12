#include "desktop_source.hpp"
#include "sender_common.hpp"
#include "video_pixels.hpp"

#include <condition_variable>
#include <charconv>
#include <cstdio>
#include <mutex>
#include <thread>

namespace {
using namespace std::chrono_literals;
using namespace std::string_view_literals;
using probe::Clock;
using probe::Protocol;
using Peer = rtc::PeerConnection;

constexpr auto kLifetime = 45min;
constexpr auto kLoopbackLifetime = 74s;
constexpr auto kReadLimit = 8s;
constexpr auto kGatherLimit = 4s;
constexpr auto kConnectLimit = 20s;
constexpr auto kFirstFrameLimit = 4s;
constexpr auto kMediaLimit = 5s;
constexpr auto kPoll = 10ms;

// Independent of desktop, Media Foundation, RTC teardown, and stdout. EOF or
// any post-offer byte first gets cooperative cancellation; a hung API cannot
// keep the process alive and retain a capture indefinitely after the parent stops.
class Watchdog final {
public:
    Watchdog(const Protocol &protocol, Clock::time_point deadline)
        : worker_([this, &protocol, deadline](std::stop_token stop) {
            auto hard = deadline + 5s;
            while (!stop.stop_requested()) {
                const auto now = Clock::now();
                if (!cancelled_ && armed_ && protocol.stopPending()) {
                    cancelled_ = true;
                    hard = std::min(hard, now + 4s);
                }
                if (now >= hard) TerminateProcess(GetCurrentProcess(), 2);
                std::this_thread::sleep_for(50ms);
            }
        }) {}

    void arm() noexcept { armed_ = true; }
    bool cancelled() const noexcept { return cancelled_; }

private:
    std::atomic_bool armed_{false}, cancelled_{false};
    std::jthread worker_; // joined before either flag or the protocol goes away
};

class Pacer final {
public:
    Pacer() : timer_(CreateWaitableTimerExW(nullptr, nullptr, CREATE_WAITABLE_TIMER_HIGH_RESOLUTION,
                                          TIMER_MODIFY_STATE | SYNCHRONIZE)) {}
    ~Pacer() { if (timer_) CloseHandle(timer_); }
    void wait(Clock::duration delay) const {
        if (delay <= 0ns) return;
        // Per-thread pacing without changing system timer, display, or network settings.
        LARGE_INTEGER due{};
        due.QuadPart = -std::max<std::int64_t>(1, std::chrono::duration_cast<std::chrono::nanoseconds>(delay).count() / 100);
        if (!timer_ || !SetWaitableTimer(timer_, &due, 0, nullptr, nullptr, FALSE)) std::this_thread::sleep_for(delay);
        else WaitForSingleObject(timer_, 100);
    }
private:
    HANDLE timer_;
};

enum class State { Connecting, Connected, Disconnected };
struct MediaDisconnected {};

class Heartbeat final {
public:
    explicit Heartbeat(const Protocol &protocol, bool metrics, std::shared_ptr<probe::BoundedRtpPacer> pacer)
        : protocol_(protocol), metrics_(metrics), pacer_(std::move(pacer)) {
        publish(); // first STAT is always after FORMAT + complete ANSWER
        worker_ = std::jthread([this](std::stop_token stop) { monitor(stop); });
    }
    ~Heartbeat() {
        worker_.request_stop();
        worker_.join();
        // Final snapshot if counters/state changed since the last independent heartbeat.
        try {
            if (!failed && snapshot() != last_) publish();
        } catch (...) {}
    }
    void state(State value) {
        {
            const std::lock_guard lock(mutex_);
            state_ = value;
        }
        changed_.notify_one();
    }

    std::atomic<unsigned> captured{0}, encoded{0}, submitted{0};
    std::atomic<std::uint64_t> fresh{0}, encodedBytes{0}, sentBytes{0}, queueAgeMs{0}, droppedAus{0};
    std::atomic_bool failed{false};

private:
    struct Snapshot {
        State state;
        unsigned captured, encoded, submitted;
        bool operator==(const Snapshot &) const = default;
    };

    Snapshot snapshot() const {
        // The producer increments in forward order; taking snapshots in reverse
        // order keeps captured >= encoded >= submitted even during encoding.
        const auto s = submitted.load(), e = encoded.load(), c = captured.load();
        return {state_.load(), c, e, s};
    }
    void publish() {
        const auto s = snapshot();
        const auto label = s.state == State::Connected ? "connected" :
                           s.state == State::Disconnected ? "disconnected" : "connecting";
        std::string output = "STAT " + std::string(label) + " " + std::to_string(s.captured) + " " +
                        std::to_string(s.encoded) + " " + std::to_string(s.submitted) + "\n";
        const auto now = Clock::now();
        if (metrics_ && now >= nextMetric_) {
            output += "METRIC " + std::to_string(fresh.load()) + " " + std::to_string(encodedBytes.load()) + " " +
                      std::to_string(sentBytes.load()) + " " + std::to_string(pacer_->currentAgeMs()) + " " +
                      std::to_string(droppedAus.load()) + "\n";
            nextMetric_ = now + 1s;
        }
        protocol_.write(output);
        last_ = s;
    }
    void monitor(std::stop_token stop) noexcept {
        try {
            std::unique_lock lock(mutex_);
            while (!stop.stop_requested()) {
                changed_.wait_for(lock, stop, 1s, [this] { return state_ != last_.state; });
                if (stop.stop_requested()) break;
                lock.unlock(); // a blocked output pipe cannot block STOP detection or the media loop
                publish();
                lock.lock();
            }
        } catch (...) { failed = true; }
    }

    const Protocol &protocol_;
    const bool metrics_;
    const std::shared_ptr<probe::BoundedRtpPacer> pacer_;
    Clock::time_point nextMetric_{};
    std::atomic<State> state_{State::Connecting};
    Snapshot last_{};
    std::mutex mutex_;
    std::condition_variable_any changed_;
    std::jthread worker_;
};

const char *run(Protocol &protocol, Watchdog &watchdog, const probe::DesktopOptions &opts,
                Clock::time_point started, Clock::time_point deadline) {
    const auto &endpoints = opts.endpoints;
    const auto size = opts.monitor ? opts.monitor->size : probe::kLoopbackSource;
    const auto wire = protocol.waitOffer(started + kReadLimit);
    watchdog.arm();
    const auto stopped = [&] { return watchdog.cancelled() || protocol.stopPending(); };
    if (stopped()) return "stopped";
    const auto offer = probe::sanitizeOffer(wire, endpoints.peer, size, opts.preset, opts.monitor && opts.preset.fps > 30);
    auto format = offer.format;
    if (stopped()) return "stopped";

    // Only codec configuration, no desktop API or frames, before the connection gate.
    probe::MfRuntime mf;
    std::unique_ptr<probe::DesktopEncoder> encoder;
    if (!opts.monitor) {
        probe::H264Encoder::verifyDesktopPreset(format, offer.level);
        encoder = probe::DesktopEncoder::software(format,offer.level);
    }
    if (stopped()) return "stopped";
    probe::RtcRuntime runtime;
    Peer pc(probe::privateIce(endpoints.bind));
    const auto media = probe::addVideoTrack(pc, offer, "desktop", true);
    probe::installOffer(pc, offer);
    const auto gatherBy = std::min(deadline, Clock::now() + kGatherLimit);
    while (pc.gatheringState() != Peer::GatheringState::Complete) {
        if (stopped()) return "stopped";
        if (Clock::now() >= gatherBy) return "ice_timeout";
        std::this_thread::sleep_for(kPoll);
    }
    const auto local = pc.localDescription();
    if (!local) throw std::runtime_error("missing local description");
    const auto answer = probe::verifyAnswer(*local, offer, endpoints.bind);
    if (!probe::asciiSdp(answer.sdp)) throw std::runtime_error("invalid local SDP encoding");
    if (stopped()) return "stopped";
    protocol.write("FORMAT " + std::to_string(format.width) + " " + std::to_string(format.height) + " " +
                   std::to_string(format.fps) + " " + std::to_string(format.bitrate) + "\nANSWER " +
                   std::to_string(answer.sdp.size()) + "\n" + answer.sdp);
    Heartbeat stats(protocol, opts.protocol2, media.pacer);
    const auto disconnected = [&] { stats.state(State::Disconnected); return "ice_timeout"; };
    const auto connectBy = std::min(deadline, Clock::now() + kConnectLimit);
    std::optional<std::uint16_t> remotePort;
    while (!remotePort) {
        if (stopped()) return "stopped";
        if (stats.failed) throw probe::OutputClosed{};
        const auto state = pc.state();
        if (pc.iceState() == Peer::IceState::Completed && state == Peer::State::Connected && media.track->isOpen()) {
            // Wait for nomination as well as certificate-verified DTLS/SRTP;
            // a provisional peer-reflexive check is not a capture gate.
            remotePort = probe::privatePeerPort(pc, endpoints, answer.port);
            if (!remotePort) return disconnected();
        } else if (Clock::now() >= connectBy || state == Peer::State::Failed || state == Peer::State::Closed) {
            return disconnected();
        } else {
            std::this_thread::sleep_for(kPoll);
        }
    }
    const auto ready = [&] {
        return pc.iceState() == Peer::IceState::Completed && pc.state() == Peer::State::Connected &&
               media.track->isOpen() && probe::privatePeerPort(pc, endpoints, answer.port) == remotePort;
    };
    if (stopped()) return "stopped";
    if (!ready()) return disconnected();
    stats.state(State::Connected);
    struct CancelPacer { std::shared_ptr<probe::BoundedRtpPacer> pacer; ~CancelPacer() { pacer->cancel(); } } cancelPacer{media.pacer};

    std::unique_ptr<probe::DesktopCapture> desktop;
    std::unique_ptr<probe::Nv12Scaler> testScaler;
    std::vector<std::uint32_t> testPixels;
    if (opts.monitor) {
        desktop = std::make_unique<probe::DesktopCapture>(*opts.monitor, format);
        encoder = probe::DesktopEncoder::physical(format,offer.level,desktop->adapterLuid(),desktop->refreshRate(),stopped);
    } else {
        // Explicit isolated mode, no display, desktop or D3D calls, even after authentication.
        testScaler = std::make_unique<probe::Nv12Scaler>(size, format);
        testPixels.resize(std::size_t(size.width) * size.height);
    }
    if (opts.protocol2) protocol.write("ENGINE " + std::string(encoder->engine()) + "\n");
    media.pacer->setGate([&] {
        if (stopped() || Clock::now() >= deadline) return false;
        if (!ready()) { stats.state(State::Disconnected); throw MediaDisconnected{}; }
        if (desktop) desktop->verifyLive(); // selected physical output/desktop gate after pacing too
        return true;
    });
    std::vector<std::uint8_t> nv12(format.nv12Bytes());
    Pacer pacer;
    const auto period = std::chrono::nanoseconds(1'000'000'000 / format.fps);
    const auto mediaEpoch = Clock::now();
    auto nextFrame = mediaEpoch;
    probe::KeyframeLimiter commandLimiter;
    const auto firstFrameBy = nextFrame + kFirstFrameLimit;
    auto lastSubmitted = nextFrame;
    std::uint32_t index = 0, lastIdr = 0;
    bool havePixels = false, needIdr = true;
    while (true) {
        const auto now = Clock::now();
        if (stopped()) return "stopped";
        if (stats.failed) throw probe::OutputClosed{};
        if (now >= deadline) return stats.submitted ? "ok" : "encode_failed";
        if (!ready()) return disconnected(); // Never recapture/rebind after a pair change or media loss.
        if (now < nextFrame) {
            pacer.wait(std::min<Clock::duration>(kPoll, nextFrame - now));
            continue;
        }
        nextFrame += period;
        bool fresh = false;
        if (desktop) {
            fresh = desktop->grab(nv12);
            havePixels = fresh || havePixels;
        } else {
            probe::paintDesktopLikeBgra(testPixels, size, index);
            testScaler->convert(testPixels, size.width, nv12);
            havePixels = fresh = true;
        }
        if (!havePixels) {
            if (Clock::now() >= firstFrameBy) throw probe::CaptureError("DXGI produced no initial frame");
            continue;
        }
        if (stopped()) return "stopped";
        if (!ready()) return disconnected();
        if (fresh) ++stats.fresh;
        ++stats.captured; // New source image or a repeat of the last verified selected-output frame.
        const bool wireFeedback = media.keyframeRequested->exchange(false, std::memory_order_relaxed);
        const bool commandFeedback = protocol.takeKeyframe();
        const bool pli = (wireFeedback || commandFeedback) && commandLimiter.accept(Clock::now());
        const bool requestIdr = needIdr || pli || index - lastIdr >= format.fps;
        // Timestamp after obtaining the current image, before MF. Overload
        // skips wall-clock slots rather than renumbering emitted frames.
        const auto pts = std::chrono::duration_cast<std::chrono::nanoseconds>(Clock::now() - mediaEpoch).count() / 100;
        std::vector<probe::AccessUnit> units;
        bool rateRejected=false;
        if (const auto rate = protocol.takeRate()) {
            const auto reject = [&] { rateRejected=true; protocol.write("REJECT " + std::to_string(rate->revision) + " unsupported_preset\n"); };
            if (rate->bitrate < probe::kMinDesktopBitrate || rate->bitrate > offer.maxBitrate) reject();
            else if (rate->bitrate == format.bitrate) {
                protocol.write("CONFIG " + std::to_string(rate->revision) + " " + std::to_string(format.fps) +
                               " " + std::to_string(format.bitrate) + "\n");
            } else {
                auto proposed = format;
                proposed.bitrate = rate->bitrate;
                try {
                    auto replacement = encoder->rebuild(proposed);
                    auto candidate = replacement->encodeNv12At(nv12,index,pts,true,true);
                    if (candidate.empty() || !candidate.front().idr || candidate.size()!=1)
                        throw probe::EncoderError("RATE replacement produced no verified first IDR");
                    if (stopped()) return "stopped";
                    if (!ready()) return disconnected();
                    if (desktop) desktop->verifyLive();
                    const auto candidateAge = Clock::now() - (mediaEpoch + std::chrono::nanoseconds(pts*100));
                    if (!media.canSendFresh(candidate.front(),proposed.bitrate,300ms-candidateAge-10ms))
                        throw probe::EncoderError("RATE initial IDR cannot fit remaining capture-age RTP budget");
                    encoder.swap(replacement);
                    format = proposed;
                    media.pacer->configure(format.bitrate);
                    needIdr = true;
                    units = std::move(candidate);
                    protocol.write("CONFIG " + std::to_string(rate->revision) + " " + std::to_string(format.fps) +
                                   " " + std::to_string(format.bitrate) + "\n");
                } catch (const probe::EncoderError &) { reject(); }
            }
        }
        if (rateRejected && Clock::now()-(mediaEpoch+std::chrono::nanoseconds(pts*100)) > 100ms) {
            // A failed slow probe must not feed its now-stale raw sample into
            // the retained old encoder. Skip only unencoded input; its intact
            // reference chain resumes from a fresh capture on the next pass.
            ++index;
            nextFrame=Clock::now();
            continue;
        }
        if (units.empty()) units = encoder->encodeNv12At(nv12, index, pts, requestIdr);
        ++index;
        stats.encoded.fetch_add(static_cast<unsigned>(units.size()));
        for (const auto &unit : units) {
            stats.encodedBytes += unit.bytes.size();
            if (needIdr && !unit.idr) continue;
            if (desktop) desktop->verifyLive(); // Drop an encoded frame across a desktop or mode change.
            if (stopped()) return "stopped";
            if (!ready()) return disconnected();
            bool dispatched=false;
            try {
                if (std::chrono::duration_cast<std::chrono::nanoseconds>(Clock::now() - mediaEpoch).count() / 100 - unit.pts > 3'000'000)
                    throw probe::SendBudgetError("Encoded AU is older than300ms capture deadline");
                media.pacer->sourceDeadline = mediaEpoch + std::chrono::nanoseconds(unit.pts*100) + 300ms;
                dispatched=media.send(unit);
            } catch (const probe::SendBudgetError &) { ++stats.droppedAus; throw; }
            if (dispatched) {
                stats.sentBytes = media.pacer->sentBytes;
                stats.queueAgeMs = media.pacer->lastAgeMs;
                lastSubmitted = Clock::now();
                ++stats.submitted;
                if (unit.idr) { lastIdr = unit.index; needIdr = false; }
            } else {
                needIdr = true;
            }
        }
        const auto after = Clock::now();
        if (after - lastSubmitted >= kMediaLimit) return "encode_failed";
        if (nextFrame + period <= after) nextFrame = after + period; // do not catch up with a burst
    }
}
} // namespace

int main(int argc, const char *const *argv) {
    if (argc == 2 && std::string_view(argv[1]) == "--capabilities") {
        std::puts(R"({"protocolVersions":[1,2],"defaultFps":30,"defaultBitrate":8000000,"requestedFps":[30,60,90,144],"physicalMaxFps":144,"physicalFpsPolicy":"above30-requires-approved720geometry-exact-source-refresh-and-adapter-matched-hardware-output","hardwareGeometries":[[1280,720],[1152,720]],"minBitrate":500000,"maxBitrate":30000000,"maxH264Level":42,"supports500Mbps":false,"highFpsHardwareVerified":false,"encoder":"runtime-selected-software-or-adapter-matched-hardware-mf","defaultPhysicalEngine":"software-mf","hardwareTrialFps":[60,90,144],"audio":false,"nack":false,"productionDeadlineSeconds":2700,"rtpBudgetPercent":110,"burstMs":10,"pacingMaxAgeMs":300,"pacingMaxBytes":1048576,"liveRate":true})");
        return 0;
    }
    if (argc == 6 && std::string_view(argv[1]) == "--encode-self-test") {
        try {
            unsigned fps = 0, bitrate = 0;
            const auto parse = [](const char *text, unsigned &v) {
                const auto end = text + std::char_traits<char>::length(text);
                const auto r = std::from_chars(text, end, v);
                return r.ec == std::errc{} && r.ptr == end;
            };
            if (std::string_view(argv[2]) != "--fps" || std::string_view(argv[4]) != "--bitrate" ||
                !parse(argv[3], fps) || !parse(argv[5], bitrate) || !probe::validDesktopPreset({fps, bitrate}))
                throw probe::UnsupportedPreset("Invalid self-test preset");
            const probe::VideoFormat format{1280,720,fps,bitrate};
            unsigned level = 0;
            for (const auto l : {31u,32u,40u,41u,42u}) if (probe::fitsLevel(format,l)) { level=l; break; }
            if (!level) throw probe::UnsupportedPreset("Self-test exceeds level ceiling");
            probe::MfRuntime mf;
            probe::H264Encoder::verifyDesktopPreset(format, level);
            std::printf("SELFTEST 1280 720 %u %u %u software_mf_configured_not_throughput_verified\n",fps,bitrate,level);
            return 0;
        } catch (const std::exception &error) {
            std::fprintf(stderr,"self-test: %s\n",error.what());
            std::puts("END unsupported_preset");
            return 1;
        }
    }
    const auto started = Clock::now();
    Protocol protocol;
    const char *reason = "internal_error";
    try {
        const auto opts = probe::parseDesktopArguments(argc, argv);
        protocol.version2(opts && opts->protocol2);
        const auto deadline = started + (opts && !opts->monitor ? kLoopbackLifetime : kLifetime);
        Watchdog watchdog(protocol, deadline);
        try {
            if (opts) reason = run(protocol, watchdog, *opts, started, deadline);
            else {
                for (int i = 1; i < argc; ++i)
                    if (std::string_view(argv[i]) == "--fps" || std::string_view(argv[i]) == "--bitrate")
                        reason = "unsupported_preset";
            }
        } catch (const probe::Stopped &) {
            reason = "stopped";
        } catch (const probe::UnsupportedPreset &error) {
            std::fprintf(stderr, "desktop preset: %s\n", error.what());
            reason = "unsupported_preset";
        } catch (const MediaDisconnected &) {
            reason = "ice_timeout";
        } catch (const probe::SendBudgetError &error) {
            std::fprintf(stderr, "desktop pacing: %s\n", error.what());
            reason = protocol.stopPending() ? "stopped" : "send_budget_exceeded";
        } catch (const probe::InvalidOffer &) {
            reason = "invalid_offer";
        } catch (const probe::DisplayChanged &) {
            reason = "display_changed";
        } catch (const probe::CaptureError &error) {
            std::fprintf(stderr, "desktop capture: %s\n", error.what());
            reason = "capture_failed";
        } catch (const probe::EncoderError &error) {
            std::fprintf(stderr, "desktop encoder: %s\n", error.what());
            reason = "encode_failed";
        } catch (const probe::OutputClosed &) {
            return 0;
        } catch (...) {
            std::fputs("desktop: native sender failure\n", stderr);
        }
        protocol.write("END " + std::string(reason) + "\n");
    } catch (const probe::OutputClosed &) {
        return 0;
    } catch (...) {
        try { protocol.write("END internal_error\n"); } catch (...) {}
        return 1;
    }
    return reason == "ok"sv || reason == "stopped"sv ? 0 : 1;
}
