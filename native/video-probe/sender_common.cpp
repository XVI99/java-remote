#include "sender_common.hpp"

#include <array>
#include <charconv>
#include <random>
#include <thread>
#include <utility>

namespace probe {
using namespace std::chrono_literals;
using namespace std::string_view_literals;

Protocol::Protocol() : input_(GetStdHandle(STD_INPUT_HANDLE)), output_(GetStdHandle(STD_OUTPUT_HANDLE)),
                       type_(GetFileType(input_)) {}

std::string Protocol::waitOffer(Clock::time_point deadline) {
    std::string bytes;
    std::size_t expected = 0, body = 0;
    while (Clock::now() < deadline) {
        std::array<char, 4096> buffer{};
        const auto count = readAvailable(buffer.data(), static_cast<DWORD>(buffer.size()));
        if (eof_) {
            if (bytes.empty()) throw Stopped{};
            throw InvalidOffer{};
        }
        bytes.append(buffer.data(), count);
        if (expected == 0) {
            const auto end = bytes.find('\n');
            if (end != std::string::npos) {
                constexpr auto prefix = "OFFER "sv;
                if (!bytes.starts_with(prefix) || end <= prefix.size() || end > prefix.size() + 5)
                    throw InvalidOffer{};
                const char *last = bytes.data() + end;
                const auto result = std::from_chars(bytes.data() + prefix.size(), last, expected);
                if (result.ec != std::errc{} || result.ptr != last || expected == 0 || expected > kMaxSdp)
                    throw InvalidOffer{};
                body = end + 1;
            } else if (bytes.size() > 11) {
                throw InvalidOffer{};
            }
        }
        if (expected != 0 && bytes.size() >= body + expected) {
            if (version2_) controlBytes_ = bytes.substr(body + expected);
            else trailing_ = bytes.size() > body + expected;
            return bytes.substr(body, expected);
        }
        if (count == 0) std::this_thread::sleep_for(10ms);
    }
    throw InvalidOffer{};
}

bool Protocol::cancelled() {
    if (trailing_ || eof_) return true;
    char byte = '\0';
    return readAvailable(&byte, 1) != 0 || eof_;
}

void Protocol::pollControl() {
    // Called only after OFFER. Reads at most 4KiB per poll; hard bounded line,
    // retained buffer and one outstanding configuration. Any malformed control
    // is a hard stop, never an arbitrary shell command or unbounded text queue.
    if (!version2_ || controlStopped_) return;
    std::array<char, 4096> bytes{};
    const auto count = readAvailable(bytes.data(), static_cast<DWORD>(bytes.size()));
    if (eof_) { controlStopped_ = true; return; }
    controlBytes_.append(bytes.data(), count);
    if (controlBytes_.size() > 4096) { controlStopped_ = true; return; }
    for (;;) {
        const auto newline = controlBytes_.find('\n');
        if (newline == std::string::npos) {
            if (controlBytes_.size() > 80) controlStopped_ = true;
            return;
        }
        const auto line = controlBytes_.substr(0, newline);
        controlBytes_.erase(0, newline + 1);
        if (line == "STOP") { controlStopped_ = true; return; }
        if (line == "KEYFRAME") { controlKeyframe_ = true; continue; }
        if (line.starts_with("RATE ") && !rate_) {
            const auto space = line.find(' ', 5);
            std::uint64_t revision = 0;
            unsigned bitrate = 0;
            const auto end = line.data() + line.size();
            if (space != std::string::npos) {
                const auto r = std::from_chars(line.data() + 5, line.data() + space, revision);
                const auto b = std::from_chars(line.data() + space + 1, end, bitrate);
                if (r.ec == std::errc{} && r.ptr == line.data() + space &&
                    b.ec == std::errc{} && b.ptr == end && revision > lastRevision_ &&
                    revision <= 9'007'199'254'740'991ull) {
                    lastRevision_ = revision;
                    rate_ = Rate{revision, bitrate};
                    continue;
                }
            }
        }
        controlStopped_ = true;
        return;
    }
}

bool Protocol::stopPending() const noexcept {
    try {
        const std::lock_guard lock(controlMutex_);
        auto &self = *const_cast<Protocol *>(this);
        if (version2_) {
            self.pollControl();
            return controlStopped_;
        }
        DWORD bytes = 0;
        return trailing_ || eof_ || type_ != FILE_TYPE_PIPE ||
               !PeekNamedPipe(input_, nullptr, 0, nullptr, &bytes, nullptr) || bytes != 0;
    } catch (...) { return true; }
}

std::optional<Protocol::Rate> Protocol::takeRate() {
    const std::lock_guard lock(controlMutex_);
    auto result = rate_;
    rate_.reset();
    return result;
}
bool Protocol::takeKeyframe() {
    const std::lock_guard lock(controlMutex_);
    return std::exchange(controlKeyframe_, false);
}

void Protocol::write(std::string_view bytes) const {
    const std::lock_guard lock(writeMutex_);
    while (!bytes.empty()) {
        DWORD written = 0;
        if (!WriteFile(output_, bytes.data(), static_cast<DWORD>(bytes.size()), &written, nullptr) || written == 0)
            throw OutputClosed{};
        bytes.remove_prefix(written);
    }
}

void Protocol::answer(const std::string &sdp) const {
    // Do not send a partial header from a malformed/generated non-ASCII description.
    if (!asciiSdp(sdp)) throw std::runtime_error("answer size or encoding");
    write("ANSWER " + std::to_string(sdp.size()) + "\n" + sdp);
}

DWORD Protocol::readAvailable(char *bytes, DWORD capacity) {
    DWORD available = capacity;
    if (type_ == FILE_TYPE_PIPE) {
        if (!PeekNamedPipe(input_, nullptr, 0, nullptr, &available, nullptr)) {
            eof_ = true;
            return 0;
        }
    } else if (type_ != FILE_TYPE_DISK) {
        eof_ = true;
        return 0; // binary parent pipe, not an interactive console
    }
    if (available == 0) return 0;
    DWORD count = 0;
    if (!ReadFile(input_, bytes, std::min(available, capacity), &count, nullptr) || count == 0)
        eof_ = true;
    return count;
}

RtcRuntime::RtcRuntime() {
    rtc::InitLogger(rtc::LogLevel::None); // Dependency diagnostics may contain ICE credentials/SDP.
    rtc::SetThreadPoolSize(4);
}

RtcRuntime::~RtcRuntime() noexcept {
    try {
        auto done = rtc::Cleanup();
        if (done.valid()) done.wait();
    } catch (...) {
        // DLL teardown is best effort; the process is independently deadline bounded.
    }
}

Answer verifyAnswer(const rtc::Description &answer, const Offer &offer, const std::string &bind) {
    using Description = rtc::Description;
    if (answer.type() != Description::Type::Answer || answer.role() == Description::Role::ActPass ||
        answer.mediaCount() != 1 || !answer.ended())
        throw std::runtime_error("unexpected local description");
    const auto entry = answer.media(0);
    const auto media = std::get_if<const Description::Media *>(&entry);
    if (!media || (*media)->type() != "video" || (*media)->mid() != offer.mid || (*media)->isRemoved() ||
        (*media)->direction() != Description::Direction::SendOnly ||
        (*media)->payloadTypes() != std::vector<int>{offer.pt})
        throw std::runtime_error("unexpected local track");
    const auto map = (*media)->rtpMap(offer.pt);
    if (!map || map->format != "H264" || map->clockRate != 90000 || map->fmtps != std::vector{offer.fmtp})
        throw std::runtime_error("unexpected local H264 mapping");

    const auto candidates = answer.candidates();
    if (candidates.size() != 1) throw std::runtime_error("expected exactly one bound UDP candidate");
    const auto &candidate = candidates.front();
    const auto port = hostCandidate(std::string(candidate), bind);
    if (!port || !candidate.isResolved() || candidate.family() != rtc::Candidate::Family::Ipv4 ||
        candidate.address() != bind || candidate.port() != *port)
        throw std::runtime_error("candidate not bound to requested address");

    // libdatachannel generates LS for every media section. Do not add an unoffered group.
    const auto generated = answer.generateSdp();
    const auto expectedMedia = "m=video " + std::to_string(*port) + " UDP/TLS/RTP/SAVPF " + std::to_string(offer.pt);
    const auto expectedConnection = "c=IN IP4 " + bind;
    bool haveMedia = false, haveConnection = false;
    std::string sdp;
    for (std::string_view next = generated; !next.empty();) {
        const auto end = next.find("\r\n");
        if (end == std::string_view::npos) throw std::runtime_error("unexpected SDP newline");
        const auto line = next.substr(0, end);
        next.remove_prefix(end + 2);
        if (line.starts_with("a=group:LS ") || (!offer.bundle && line.starts_with("a=group:BUNDLE "))) continue;
        if (line.starts_with("m=")) {
            if (haveMedia || line != expectedMedia) throw std::runtime_error("unexpected video payload");
            haveMedia = true;
        } else if (line.starts_with("c=")) {
            if (haveConnection || line != expectedConnection) throw std::runtime_error("unexpected connection address");
            haveConnection = true;
        }
        sdp.append(line);
        sdp.append("\r\n");
    }
    if (!haveMedia || !haveConnection) throw std::runtime_error("missing bound video description");
    return {std::move(sdp), *port};
}

void installOffer(rtc::PeerConnection &pc, const Offer &offer) {
    using Description = rtc::Description;
    try {
        // Setting the remote offer first makes the full ICE answerer controlled.
        pc.setRemoteDescription(Description(offer.sdp, Description::Type::Offer));
    } catch (const std::invalid_argument &) {
        throw InvalidOffer{};
    }
    pc.setLocalDescription(Description::Type::Answer);
    pc.gatherLocalCandidates();
}

bool VideoTrack::send(const AccessUnit &unit, unsigned ticksPerFrame) const {
    // Desktop carries the MFT output PTS, including skipped/irregular capture
    // intervals. The legacy card deliberately retains its historical timebase.
    rtp->timestamp = rtp->startTimestamp + (ticksPerFrame ? unit.index * ticksPerFrame :
        static_cast<std::uint32_t>(std::uint64_t(unit.pts) * 9 / 1000));
    const bool sent = track->send(reinterpret_cast<const rtc::byte *>(unit.bytes.data()), unit.bytes.size());
    return pacer ? pacer->lastSent : sent;
}

bool VideoTrack::canSendFresh(const AccessUnit &unit, unsigned bitrate, Clock::duration remainingAge) const {
    const auto availableNs = std::min<std::int64_t>(250'000'000,
        std::chrono::duration_cast<std::chrono::nanoseconds>(remainingAge).count());
    if (availableNs <= 0) return false;
    auto config = std::make_shared<rtc::RtpPacketizationConfig>(rtp->ssrc,rtp->cname,rtp->payloadType,90'000);
    rtc::H264RtpPacketizer packetizer(rtc::NalUnit::Separator::LongStartSequence,config,1100);
    const auto *first = reinterpret_cast<const rtc::byte *>(unit.bytes.data());
    rtc::message_vector packets{rtc::make_message(first,first+unit.bytes.size())};
    packetizer.outgoing(packets,[](auto){});
    std::size_t bytes=0;
    for(const auto &p:packets)bytes+=p->size();
    const auto budget=std::uint64_t(bitrate)*110/100;
    const auto burst=std::max<std::uint64_t>(2400,budget/800);
    // Never adopt a replacement whose first IDR cannot leave within the
    // ACTUAL remaining capture-age budget after its measured encode wait.
    return packets.size()<=BoundedRtpPacer::maxPackets && bytes<=BoundedRtpPacer::absoluteBytes &&
           bytes<=budget*static_cast<std::uint64_t>(availableNs)/8'000'000'000ull+burst;
}

VideoTrack addVideoTrack(rtc::PeerConnection &pc, const Offer &offer, std::string_view label, bool paced) {
    using Description = rtc::Description;
    const auto ssrc = std::random_device{}();
    const auto prefix = std::string(label) + "-";
    const auto cname = prefix + std::to_string(ssrc);
    Description::Video video(offer.mid, Description::Direction::SendOnly);
    Description::Media::RtpMap mapping(static_cast<int>(offer.pt));
    mapping.format = "H264";
    mapping.clockRate = 90000;
    mapping.addParameter(offer.fmtp);
    if (offer.pli) mapping.addFeedback("nack pli");
    if (offer.fir) mapping.addFeedback("ccm fir");
    video.addRtpMap(std::move(mapping));
    video.addSSRC(ssrc, cname, prefix + "stream", prefix + "video");
    auto track = pc.addTrack(video);

    auto rtp = std::make_shared<rtc::RtpPacketizationConfig>(ssrc, cname, offer.pt, 90000);
    const auto packetizer = std::make_shared<rtc::H264RtpPacketizer>(rtc::NalUnit::Separator::LongStartSequence,
                                                                   rtp, 1100);
    packetizer->addToChain(std::make_shared<rtc::RtcpSrReporter>(rtp));
    auto keyframeRequested = std::make_shared<std::atomic_bool>(false);
    if (offer.pli || offer.fir) {
        // Own parser handles negotiated RFC5104 FIR (PT206/FMT4), unlike the
        // stock PLI helper's legacy PT196 branch. No generic NACK responder.
        class Feedback final : public rtc::MediaHandler {
        public:
            Feedback(std::shared_ptr<std::atomic_bool> flag, bool pli, bool fir, std::uint32_t ssrc)
                : flag_(std::move(flag)), pli_(pli), fir_(fir), ssrc_(ssrc) {}
            void incoming(rtc::message_vector &messages, const rtc::message_callback &) override {
                const std::lock_guard lock(mutex_);
                for (const auto &m : messages) {
                    if (m->type != rtc::Message::Control) continue;
                    for (std::size_t i = 0; i + 4 <= m->size();) {
                        const auto *b = reinterpret_cast<const std::uint8_t *>(m->data()) + i;
                        const std::size_t size = (((unsigned(b[2]) << 8) | b[3]) + 1) * 4;
                        if ((b[0] >> 6) != 2 || size < 4 || size > m->size() - i) break;
                        const auto fmt = b[0] & 31;
                        const auto u32 = [](const std::uint8_t *p) {
                            return (std::uint32_t(p[0])<<24)|(std::uint32_t(p[1])<<16)|
                                   (std::uint32_t(p[2])<<8)|p[3];
                        };
                        if (b[1] == 206 && ((pli_ && fmt == 1 && size >= 12 && u32(b+8)==ssrc_) ||
                            (fir_ && fmt == 4 && size >= 20 && u32(b+12)==ssrc_)) && limiter_.accept(Clock::now()))
                            flag_->store(true, std::memory_order_relaxed);
                        i += size;
                    }
                }
            }
        private:
            std::shared_ptr<std::atomic_bool> flag_;
            bool pli_, fir_;
            std::uint32_t ssrc_;
            std::mutex mutex_;
            KeyframeLimiter limiter_;
        };
        packetizer->addToChain(std::make_shared<Feedback>(keyframeRequested, offer.pli, offer.fir, ssrc));
    }
    std::shared_ptr<BoundedRtpPacer> pacer;
    if (paced) {
        pacer = std::make_shared<BoundedRtpPacer>(offer.format.bitrate);
        packetizer->addToChain(pacer); // after H264 packetization AND SR generation
    }
    track->setMediaHandler(packetizer);
    return {std::move(track), std::move(rtp), std::move(keyframeRequested), std::move(pacer)};
}

} // namespace probe
