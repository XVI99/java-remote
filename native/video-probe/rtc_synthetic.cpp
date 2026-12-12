#include "sender_common.hpp"

#include <cstdio>
#include <thread>

namespace {
using namespace std::chrono_literals;
using namespace std::string_view_literals;
using probe::AccessUnit;
using probe::Clock;
using probe::OutputClosed;
using probe::Protocol;
using probe::Stopped;
using Peer = rtc::PeerConnection;

constexpr auto kLifetime = 74s;
constexpr auto kReadLimit = 8s;
constexpr auto kGatherLimit = 4s;
constexpr auto kConnectLimit = 20s;
constexpr auto kLostLimit = 5s;
constexpr auto kPoll = 10ms;
constexpr auto kFramePeriod = std::chrono::nanoseconds(1000000000 / probe::kFps);

// The Java owner normally keeps draining both pipes. A final backstop bounds the
// process even if a synchronous system component or a blocked stdout pipe stalls.
class Deadline final {
public:
    Deadline() {
        done_ = CreateEventW(nullptr, TRUE, FALSE, nullptr);
        if (!done_) throw std::runtime_error("deadline event unavailable");
        worker_ = CreateThread(nullptr, 0, watchdog, done_, 0, nullptr);
        if (!worker_) {
            CloseHandle(done_);
            throw std::runtime_error("deadline thread unavailable");
        }
    }
    ~Deadline() {
        SetEvent(done_);
        WaitForSingleObject(worker_, INFINITE);
        CloseHandle(worker_);
        CloseHandle(done_);
    }
    Deadline(const Deadline &) = delete;
    Deadline &operator=(const Deadline &) = delete;

private:
    static DWORD WINAPI watchdog(void *event) {
        if (WaitForSingleObject(event, 79000) != WAIT_OBJECT_0)
            TerminateProcess(GetCurrentProcess(), 2);
        return 0;
    }
    HANDLE done_ = nullptr;
    HANDLE worker_ = nullptr;
};

class Stats final {
public:
    Stats(const Protocol &protocol, std::size_t encoded) : encoded(encoded), protocol_(protocol) {}

    void publish(std::string_view state, bool force = false) {
        const auto now = Clock::now();
        if (!force && now < next_) return;
        if (!force || state != state_ || encoded != encoded_ || submitted != submitted_) {
            protocol_.write("STAT " + std::string(state) + " " + std::to_string(encoded) + " " +
                            std::to_string(submitted) + "\n");
            state_ = state;
            encoded_ = encoded;
            submitted_ = submitted;
        }
        next_ = now + 1s;
    }

    std::size_t encoded, submitted = 0;

private:
    const Protocol &protocol_;
    Clock::time_point next_{};
    std::string_view state_;
    std::size_t encoded_ = 0, submitted_ = 0;
};

const char *stream(Protocol &protocol, const probe::Endpoints &endpoints, const probe::Offer &offer,
                   probe::H264Encoder &encoder, std::vector<AccessUnit> warmup, std::uint32_t index,
                   Clock::time_point deadline) {
    probe::RtcRuntime runtime;
    Peer pc(probe::privateIce(endpoints.bind));
    const auto media = probe::addVideoTrack(pc, offer, "synthetic");
    if (protocol.cancelled()) return "stopped";
    probe::installOffer(pc, offer);
    const auto gatherBy = std::min(deadline, Clock::now() + kGatherLimit);
    while (pc.gatheringState() != Peer::GatheringState::Complete) {
        if (protocol.cancelled()) return "stopped";
        if (Clock::now() >= gatherBy) return "ice_timeout";
        std::this_thread::sleep_for(kPoll);
    }
    const auto local = pc.localDescription();
    if (!local) throw std::runtime_error("missing local description");
    const auto answer = probe::verifyAnswer(*local, offer, endpoints.bind);
    if (protocol.cancelled()) return "stopped";
    protocol.answer(answer.sdp);

    Stats stats(protocol, warmup.size());
    std::string_view state = "connecting";
    stats.publish(state);
    const auto connectBy = std::min(deadline, Clock::now() + kConnectLimit);
    auto lastReady = Clock::now();
    auto nextFrame = lastReady;
    auto lastSubmitted = lastReady;
    bool everReady = false, wasReady = false, needIdr = true;
    std::uint32_t lastIdrIndex = 0;

    const auto submit = [&](const AccessUnit &unit) {
        if (needIdr && !unit.idr) return;
        // Gate every media submission, including after a possible ICE pair change.
        if (!probe::privatePair(pc, endpoints, answer.port)) throw std::runtime_error("unexpected ICE pair");
        if (media.send(unit, probe::kRtpTicksPerFrame)) {
            ++stats.submitted;
            lastSubmitted = Clock::now();
            if (unit.idr) {
                lastIdrIndex = unit.index;
                needIdr = false;
            }
        } else {
            needIdr = true;
        }
    };

    const auto end = [&](const char *reason) {
        stats.publish(state, true);
        return reason;
    };
    while (true) {
        const auto now = Clock::now();
        if (protocol.cancelled()) return end("stopped");
        if (now >= deadline) return end(stats.submitted != 0 ? "ok" : "ice_timeout");
        const auto pcState = pc.state();
        const bool ready = pcState == Peer::State::Connected && media.track->isOpen();
        if (ready && !probe::privatePair(pc, endpoints, answer.port)) {
            state = "disconnected";
            return end("ice_timeout");
        }
        state = ready ? "connected" : (everReady || pcState == Peer::State::Disconnected ||
                                         pcState == Peer::State::Failed || pcState == Peer::State::Closed
                                          ? "disconnected" : "connecting");
        if (!ready && (pcState == Peer::State::Failed || pcState == Peer::State::Closed ||
                       (!everReady && now >= connectBy) || (everReady && now - lastReady >= kLostLimit)))
            return end("ice_timeout");
        stats.publish(state);
        if (ready) {
            lastReady = now;
            if (!wasReady) {
                everReady = true;
                needIdr = true;
                lastSubmitted = now;
                for (const auto &unit : warmup) submit(unit);
                warmup.clear();
                nextFrame = Clock::now() + (stats.submitted ? kFramePeriod : 0ns);
            }
            if (now >= nextFrame) {
                const bool feedback = index - lastIdrIndex >= 5 &&
                                      media.keyframeRequested->exchange(false, std::memory_order_relaxed);
                const bool request = needIdr || feedback || index - lastIdrIndex >= probe::kGopFrames;
                auto units = encoder.encode(index++, request);
                stats.encoded += units.size();
                for (const auto &unit : units) submit(unit);
                if (now - lastSubmitted >= kLostLimit) return end("encode_failed");
                nextFrame += kFramePeriod;
                if (nextFrame <= now) nextFrame = now + kFramePeriod;
            }
        }
        wasReady = ready;
        std::this_thread::sleep_for(ready ? std::min(kPoll, std::chrono::duration_cast<std::chrono::milliseconds>(
                                                            std::max(0ns, nextFrame - Clock::now()))) : kPoll);
    }
}

const char *run(Protocol &protocol, const probe::Endpoints &endpoints, Clock::time_point started) {
    const auto wire = protocol.waitOffer(started + kReadLimit);
    const auto offer = probe::sanitizeOffer(wire, endpoints.peer);
    if (protocol.cancelled()) return "stopped";
    probe::MfRuntime mf;
    probe::H264Encoder encoder(offer.level);
    std::vector<AccessUnit> warmup;
    std::uint32_t index = 0;
    while (warmup.empty() && index < 8) {
        if (protocol.cancelled()) return "stopped";
        const auto current = index++;
        warmup = encoder.encode(current, current == 0);
    }
    if (warmup.empty() || !warmup.front().idr) throw probe::EncoderError("No initial H264 IDR");
    return stream(protocol, endpoints, offer, encoder, std::move(warmup), index, started + kLifetime);
}
} // namespace

int main(int argc, const char *const *argv) {
    const auto started = Clock::now();
    Protocol protocol;
    const char *reason = "internal_error";
    try {
        Deadline bound;
        try {
            if (const auto endpoints = probe::parseArguments(argc, argv)) {
                reason = run(protocol, *endpoints, started);
            } else {
                std::fputs("synthetic: invalid endpoint arguments\n", stderr);
            }
        } catch (const Stopped &) {
            reason = "stopped";
        } catch (const probe::InvalidOffer &) {
            reason = "invalid_offer";
        } catch (const probe::EncoderError &error) {
            std::fprintf(stderr, "synthetic encoder: %s\n", error.what());
            reason = "encode_failed";
        } catch (const OutputClosed &) {
            return 0; // the parent has already left; there is no writable stdout
        } catch (...) {
            std::fputs("synthetic: native transport or protocol failure\n", stderr);
        }
        protocol.write("END " + std::string(reason) + "\n");
    } catch (const OutputClosed &) {
        return 0;
    } catch (...) {
        try { protocol.write("END internal_error\n"); } catch (...) {}
        return 1;
    }
    return reason == "ok"sv || reason == "stopped"sv ? 0 : 1;
}
