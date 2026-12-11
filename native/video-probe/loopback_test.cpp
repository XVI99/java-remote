#include <winsock2.h>
#include <ws2tcpip.h>
#include <windows.h>
#include <iphlpapi.h>

#include "h264_encoder.hpp"
#include "sdp_policy.hpp"

#include <atomic>
#include <charconv>
#include <chrono>
#include <cstdio>
#include <memory>
#include <sstream>
#include <thread>
#include <utility>
#include <vector>

namespace {
using namespace std::chrono_literals;
using namespace std::string_view_literals;
using Clock = std::chrono::steady_clock;
using Desc = rtc::Description;
constexpr auto localIp = "127.0.0.1";
constexpr auto videoPt = 109u;

struct Mode {
    probe::VideoFormat format = probe::kSyntheticFormat;
    unsigned level = 31;
    bool desktop = false;
    bool preset = false;
    bool protocol2 = false;
};
constexpr Mode kLegacy{};
constexpr Mode kFullHd{{1920, 1080, 30, 8'000'000}, 40, true};
constexpr Mode kHd{{1280, 720, 30, 8'000'000}, 31, true};

void require(bool ok, const char *message) {
    if (!ok) throw std::runtime_error(message);
}

class Handle {
public:
    Handle() = default;
    explicit Handle(HANDLE h) : h_(h) {}
    ~Handle() { reset(); }
    Handle(const Handle &) = delete;
    Handle &operator=(const Handle &) = delete;
    Handle(Handle &&other) noexcept : h_(std::exchange(other.h_, nullptr)) {}
    Handle &operator=(Handle &&other) noexcept {
        if (this != &other) reset(std::exchange(other.h_, nullptr));
        return *this;
    }
    HANDLE get() const { return h_; }
    void reset(HANDLE h = nullptr) {
        if (h_ && h_ != INVALID_HANDLE_VALUE) CloseHandle(h_);
        h_ = h;
    }
private:
    HANDLE h_ = nullptr;
};

std::pair<Handle, Handle> pipe() {
    SECURITY_ATTRIBUTES attrs{sizeof(SECURITY_ATTRIBUTES), nullptr, TRUE};
    HANDLE read = nullptr, write = nullptr;
    require(CreatePipe(&read, &write, &attrs, 8192) != 0, "create child pipe");
    return {Handle(read), Handle(write)};
}

class Child {
public:
    explicit Child(const wchar_t *exe, Mode mode, bool enableLoopback = true) : mode_(mode) {
        auto [childIn, parentIn] = pipe();
        auto [parentOut, childOut] = pipe();
        require(SetHandleInformation(parentIn.get(), HANDLE_FLAG_INHERIT, 0) != 0 &&
                SetHandleInformation(parentOut.get(), HANDLE_FLAG_INHERIT, 0) != 0, "restrict parent handles");
        SECURITY_ATTRIBUTES attrs{sizeof(SECURITY_ATTRIBUTES), nullptr, TRUE};
        Handle childErr(CreateFileW(L"NUL", GENERIC_WRITE, FILE_SHARE_READ | FILE_SHARE_WRITE,
                                   &attrs, OPEN_EXISTING, FILE_ATTRIBUTE_NORMAL, nullptr));
        require(childErr.get() != INVALID_HANDLE_VALUE, "open test stderr sink");
        STARTUPINFOW info{};
        info.cb = sizeof(info);
        info.dwFlags = STARTF_USESTDHANDLES;
        info.hStdInput = childIn.get();
        info.hStdOutput = childOut.get();
        info.hStdError = GetStdHandle(STD_ERROR_HANDLE); // retain native failures in CTest diagnostics
        PROCESS_INFORMATION process{};
        auto command = std::wstring(L"\"") + exe + L"\" --bind 127.0.0.1 --peer 127.0.0.1";
        if (enableLoopback) command += L" --loopback-test";
        if (mode.preset) command += L" --fps " + std::to_wstring(mode.format.fps) +
                                    L" --bitrate " + std::to_wstring(mode.format.bitrate);
        if (mode.protocol2) command += L" --protocol 2";
        require(CreateProcessW(exe, command.data(), nullptr, nullptr, TRUE, CREATE_NO_WINDOW, nullptr, nullptr,
                               &info, &process) != 0, "start native sender child");
        process_.reset(process.hProcess);
        id_ = process.dwProcessId;
        CloseHandle(process.hThread);
        input_ = std::move(parentIn);
        output_ = std::move(parentOut);
    }
    ~Child() {
        input_.reset();
        if (WaitForSingleObject(process_.get(), 2000) == WAIT_TIMEOUT) {
            TerminateProcess(process_.get(), 99);
            WaitForSingleObject(process_.get(), 2000);
        }
    }

    void send(std::string_view bytes) const {
        while (!bytes.empty()) {
            DWORD written = 0;
            require(WriteFile(input_.get(), bytes.data(), static_cast<DWORD>(bytes.size()), &written, nullptr) != 0 &&
                    written > 0, "write child request");
            bytes.remove_prefix(written);
        }
    }
    void offer(std::string_view sdp) const { send("OFFER " + std::to_string(sdp.size()) + "\n" + std::string(sdp)); }
    void eof() { input_.reset(); }
    DWORD pid() const { return id_; }

    void pump() {
        DWORD avail = 0;
        if (PeekNamedPipe(output_.get(), nullptr, 0, nullptr, &avail, nullptr)) {
            while (avail != 0) {
                char bytes[4096];
                DWORD got = 0;
                require(ReadFile(output_.get(), bytes, std::min<DWORD>(avail, sizeof(bytes)), &got, nullptr) && got,
                        "read child response");
                pending_.append(bytes, got);
                avail -= got;
                require(pending_.size() <= 65536, "child response exceeded test bound");
            }
        }
        while (!pending_.empty()) {
            require(ended.empty(), "child wrote after END");
            if (answerBytes_ != 0) {
                if (pending_.size() < answerBytes_) break;
                answer = pending_.substr(0, answerBytes_);
                require(probe::asciiSdp(answer), "non-ASCII answer");
                pending_.erase(0, answerBytes_);
                answerBytes_ = 0;
                continue;
            }
            const auto newline = pending_.find('\n');
            if (newline == std::string::npos) break;
            const auto line = pending_.substr(0, newline);
            pending_.erase(0, newline + 1);
            if (line.starts_with("FORMAT ")) {
                require(mode_.desktop && !formatSeen_ && answer.empty(), "unexpected FORMAT sequence");
                const auto &f = mode_.format;
                require(line == "FORMAT " + std::to_string(f.width) + " " + std::to_string(f.height) + " " +
                                std::to_string(f.fps) + " " + std::to_string(f.bitrate), "negotiated format is not truthful");
                formatSeen_ = true;
            } else if (line.starts_with("ANSWER ")) {
                require(answer.empty() && line.size() <= 12 && formatSeen_ == mode_.desktop,
                        "duplicate or invalid answer header/order");
                const auto result = std::from_chars(line.data() + 7, line.data() + line.size(), answerBytes_);
                require(result.ec == std::errc{} && result.ptr == line.data() + line.size() &&
                        answerBytes_ > 0 && answerBytes_ <= probe::kMaxSdp, "answer length invalid");
            } else if (line.starts_with("STAT ")) {
                require(!answer.empty(), "STAT before ANSWER");
                std::istringstream fields(line.substr(5));
                std::string state, extra;
                unsigned source = 0, a = 0, b = 0;
                fields >> state;
                if (mode_.desktop) fields >> source;
                require(static_cast<bool>(fields >> a >> b) && !(fields >> extra), "invalid STAT line");
                require(state == "connecting" || state == "connected" || state == "disconnected", "invalid STAT state");
                require(a >= encoded && b >= submitted && a >= b &&
                        (!mode_.desktop || (source >= captured && source >= a)), "nonmonotone STAT counters");
                if (mode_.desktop && !connected && state != "connected")
                    require(source == 0 && a == 0 && b == 0, "frames before authenticated connection");
                captured = source;
                encoded = a;
                submitted = b;
                connected |= state == "connected";
                ++stats;
            } else if (line.starts_with("ENGINE ")) {
                require(mode_.protocol2 && !answer.empty() && line == "ENGINE software-mf", "unexpected loopback ENGINE");
                engineSeen = true;
            } else if (line.starts_with("CONFIG ")) {
                require(mode_.protocol2 && !answer.empty(), "unexpected CONFIG");
                std::istringstream fields(line.substr(7));
                std::uint64_t revision = 0;
                unsigned fps = 0, bitrate = 0;
                std::string extra;
                require(static_cast<bool>(fields >> revision >> fps >> bitrate) && !(fields >> extra) &&
                        revision > configRevision && fps == mode_.format.fps && bitrate >= 500'000 && bitrate <= 30'000'000,
                        "invalid CONFIG readback");
                configRevision = revision; configBitrate = bitrate;
            } else if (line.starts_with("REJECT ")) {
                require(mode_.protocol2 && !answer.empty(), "unexpected REJECT");
                std::istringstream fields(line.substr(7));
                std::string reason, extra;
                require(static_cast<bool>(fields >> rejectedRevision >> reason) && !(fields >> extra) &&
                        reason == "unsupported_preset", "invalid REJECT");
            } else if (line.starts_with("METRIC ")) {
                require(mode_.protocol2 && !answer.empty(), "unexpected METRIC");
                std::istringstream fields(line.substr(7));
                std::uint64_t fresh=0,encodedBytes=0,sentBytes=0,age=0,dropped=0;
                std::string extra;
                require(static_cast<bool>(fields >> fresh >> encodedBytes >> sentBytes >> age >> dropped) && !(fields>>extra) &&
                        fresh >= lastFresh && encodedBytes >= lastEncodedBytes && sentBytes >= lastSentBytes && age <= 300,
                        "invalid monotonic bounded METRIC");
                lastFresh=fresh;lastEncodedBytes=encodedBytes;lastSentBytes=sentBytes;++metrics;
            } else if (line.starts_with("END ")) {
                ended = line.substr(4);
                require(ended == "ok" || ended == "stopped" || ended == "ice_timeout" ||
                        ended == "invalid_offer" || ended == "encode_failed" || ended == "internal_error" ||
                        ended == "unsupported_preset" || ended == "send_budget_exceeded" ||
                        (mode_.desktop && (ended == "capture_failed" || ended == "display_changed")), "invalid END reason");
            } else {
                throw std::runtime_error("unexpected child stdout line");
            }
        }
    }

    void waitAnswer() {
        const auto until = Clock::now() + 8s;
        while (Clock::now() < until) {
            pump();
            if (!answer.empty()) return;
            if (!ended.empty()) throw std::runtime_error("child terminated before answer: " + ended);
            std::this_thread::sleep_for(10ms);
        }
        throw std::runtime_error("child answer timed out");
    }

    void waitEnd(std::string_view reason, DWORD expectCode, Clock::duration timeout = 3s) {
        const auto until = Clock::now() + timeout;
        while (Clock::now() < until && WaitForSingleObject(process_.get(), 0) != WAIT_OBJECT_0) {
            pump();
            std::this_thread::sleep_for(10ms);
        }
        require(WaitForSingleObject(process_.get(), 0) == WAIT_OBJECT_0, "child exit timed out");
        pump();
        if (ended != reason) throw std::runtime_error("unexpected terminal reason: " + ended);
        require(pending_.empty() && answerBytes_ == 0, "output after END or truncated response");
        DWORD code = 0;
        require(GetExitCodeProcess(process_.get(), &code) && code == expectCode, "unexpected child exit code");
    }

    std::string answer, ended;
    unsigned captured = 0, encoded = 0, submitted = 0, stats = 0;
    bool connected = false;
    std::uint64_t configRevision=0,rejectedRevision=0,lastFresh=0,lastEncodedBytes=0,lastSentBytes=0;
    unsigned configBitrate=0,metrics=0;
    bool engineSeen=false;

private:
    const Mode mode_;
    bool formatSeen_ = false;
    Handle input_, output_, process_;
    DWORD id_ = 0;
    std::string pending_;
    std::size_t answerBytes_ = 0;
};

// Read-only IP Helper snapshot. The libjuice Windows event-wakeup socket may be
// ::1, but every advertised and selected ICE/media socket must be AF_INET 127.0.0.1.
void verifyUdpOwnership(DWORD pid, std::uint16_t mediaPort, bool expectMedia) {
    bool gotMedia = false;
    for (const auto family : {AF_INET, AF_INET6}) {
        DWORD size = 0, rc = ERROR_INSUFFICIENT_BUFFER;
        std::vector<std::byte> bytes;
        for (unsigned retry = 0; retry < 4; ++retry) {
            rc = GetExtendedUdpTable(bytes.empty() ? nullptr : bytes.data(), &size, FALSE,
                                     static_cast<ULONG>(family), UDP_TABLE_OWNER_PID, 0);
            if (rc != ERROR_INSUFFICIENT_BUFFER) break;
            require(size > 0 && size <= 4 * 1024 * 1024, "unexpected UDP table size");
            bytes.resize(size);
        }
        require(rc == NO_ERROR && size >= sizeof(DWORD), "cannot read UDP endpoint table");
        if (family == AF_INET) {
            const auto *table = reinterpret_cast<const MIB_UDPTABLE_OWNER_PID *>(bytes.data());
            require(offsetof(MIB_UDPTABLE_OWNER_PID, table) + table->dwNumEntries * sizeof(MIB_UDPROW_OWNER_PID)
                    <= bytes.size(), "short UDP4 table");
            for (DWORD i = 0; i < table->dwNumEntries; ++i) {
                const auto &row = table->table[i];
                if (row.dwOwningPid == pid) {
                    require(ntohl(row.dwLocalAddr) == 0x7f000001u, "test had non-loopback IPv4 UDP socket");
                    gotMedia |= ntohs(static_cast<u_short>(row.dwLocalPort)) == mediaPort;
                }
            }
        } else {
            const auto *table = reinterpret_cast<const MIB_UDP6TABLE_OWNER_PID *>(bytes.data());
            require(offsetof(MIB_UDP6TABLE_OWNER_PID, table) + table->dwNumEntries * sizeof(MIB_UDP6ROW_OWNER_PID)
                    <= bytes.size(), "short UDP6 table");
            for (DWORD i = 0; i < table->dwNumEntries; ++i) {
                const auto &row = table->table[i];
                if (row.dwOwningPid == pid)
                    require(std::all_of(row.ucLocalAddr, row.ucLocalAddr + 15, [](auto n) { return n == 0; }) &&
                            row.ucLocalAddr[15] == 1, "test had non-loopback IPv6 UDP socket");
            }
        }
    }
    require(gotMedia == expectMedia, "IPv4 media UDP socket ownership differs");
}

struct Observed {
    explicit Observed(Mode expected) : mode(expected) {}
    const Mode mode;
    std::atomic<unsigned> packets{0}, frames{0}, idrs{0}, bytes{0}, fragments{0}, rtcp{0}, bad{0}, sps{0};
    std::uint32_t lastTimestamp = 0, lastDelta = 0;
    std::atomic<unsigned> irregularIntervals{0};
    std::mutex mutex;

    void frame(const rtc::binary &data, const rtc::FrameInfo &info) {
        std::lock_guard lock(mutex);
        if (frames != 0) {
            const auto delta = info.timestamp - lastTimestamp;
            if (mode.desktop ? delta == 0 || delta > 900'000 : delta != 90'000 / mode.format.fps) ++bad;
            if (mode.desktop && frames > 1 && delta != lastDelta) ++irregularIntervals;
            lastDelta = delta;
        }
        lastTimestamp = info.timestamp;
        unsigned mask = 0;
        for (const auto n : probe::annexBNals({reinterpret_cast<const std::uint8_t *>(data.data()), data.size()})) {
            switch (n[0] & 31) {
            case 7: {
                if (n.size() < 4 || n[1] != 0x42 || (n[2] & 0x4f) != 0x40 || n[3] > mode.level) ++bad;
                if (mode.desktop) {
                    const auto size = probe::avcSpsSize(n);
                    if (!size || size->width != mode.format.width || size->height != mode.format.height ||
                        !probe::fitsLevel(mode.format, n[3])) ++bad;
                }
                ++sps;
                mask |= 1;
                break;
            }
            case 8: mask |= 2; break;
            case 5: if ((mask & 3) != 3) ++bad; mask |= 4; break;
            case 1: mask |= 8; break;
            }
        }
        if ((mask & 4) != 0) ++idrs;
        if ((mask & 12) == 0) ++bad;
        ++frames;
    }
};

class RtpMonitor final : public rtc::MediaHandler {
public:
    explicit RtpMonitor(std::shared_ptr<Observed> counts) : counts_(std::move(counts)) {}
    void incoming(rtc::message_vector &messages, const rtc::message_callback &) override {
        for (const auto &message : messages) {
            if (message->type == rtc::Message::Control) { ++counts_->rtcp; continue; }
            if (message->size() < 13 || message->size() > 1200) { ++counts_->bad; continue; }
            const auto *bytes = reinterpret_cast<const std::uint8_t *>(message->data());
            if ((bytes[0] >> 6) != 2 || (bytes[0] & 0x1f) != 0 || (bytes[1] & 0x7f) != videoPt) ++counts_->bad;
            if ((bytes[12] & 31) == 28) ++counts_->fragments;
            ++counts_->packets;
            counts_->bytes += static_cast<unsigned>(message->size());
        }
    }
private:
    std::shared_ptr<Observed> counts_;
};

std::uint16_t oneHost(const Desc &description) {
    const auto candidates = description.candidates();
    require(candidates.size() == 1, "need exactly one candidate");
    const auto port = probe::hostCandidate(std::string(candidates.front()), localIp);
    require(port.has_value(), "candidate not AF_INET loopback UDP/host");
    return *port;
}

std::string hideCandidate(std::string_view sdp, std::uint16_t receiverPort) {
    std::string hidden;
    while (!sdp.empty()) {
        const auto end = sdp.find("\r\n");
        require(end != std::string_view::npos, "receiver SDP newline");
        const auto line = sdp.substr(0, end);
        sdp.remove_prefix(end + 2);
        if (line.starts_with("a=candidate:")) {
            hidden += "a=candidate:1 1 udp 2122260223 ignored-test-candidate.local " +
                      std::to_string(receiverPort) + " typ host\r\n";
        } else {
            hidden.append(line);
            hidden.append("\r\n");
        }
    }
    return hidden;
}

struct Receiver {
    rtc::PeerConnection pc{probe::privateIce(localIp)};
    std::shared_ptr<rtc::Track> track;
    std::shared_ptr<Observed> observed;
    std::string sdp;
    std::uint16_t port = 0;

    explicit Receiver(Mode mode = kLegacy) : observed(std::make_shared<Observed>(mode)) {
        Desc::Video video("synthetic-mid", Desc::Direction::RecvOnly);
        video.addVP8Codec(96);
        video.addH264Codec(102, "profile-level-id=640c1f;packetization-mode=1"); // not a supported profile
        if (mode.desktop) {
            char profile[64]{};
            std::snprintf(profile,sizeof(profile),"profile-level-id=42e0%02x",mode.level);
            video.addH264Codec(videoPt, std::string(profile) + ";packetization-mode=1;level-asymmetry-allowed=1");
        } else {
            video.addH264Codec(videoPt); // constrained baseline, exact PT must be echoed
        }
        video.addRtxCodec(110, videoPt, 90000);
        track = pc.addTrack(video);
        auto depacketizer = std::make_shared<rtc::H264RtpDepacketizer>(rtc::NalUnit::Separator::LongStartSequence);
        depacketizer->addToChain(std::make_shared<rtc::RtcpReceivingSession>());
        depacketizer->addToChain(std::make_shared<RtpMonitor>(observed));
        track->setMediaHandler(depacketizer);
        track->onFrame([counts = observed](rtc::binary data, rtc::FrameInfo info) { counts->frame(data, info); });
        pc.setLocalDescription(Desc::Type::Offer);
        pc.gatherLocalCandidates();
        const auto until = Clock::now() + 4s;
        while (pc.gatheringState() != rtc::PeerConnection::GatheringState::Complete && Clock::now() < until)
            std::this_thread::sleep_for(10ms);
        const auto offer = pc.localDescription();
        require(offer.has_value() && offer->ended(), "receive offer did not complete gathering");
        port = oneHost(*offer);
        sdp = offer->generateSdp();
    }
};

std::uint16_t validateAnswer(Receiver &recv, const std::string &wire) {
    const Desc answer(wire, Desc::Type::Answer);
    require(answer.type() == Desc::Type::Answer && answer.role() != Desc::Role::ActPass && answer.ended() &&
            answer.mediaCount() == 1 && !answer.hasApplication(), "invalid answer envelope");
    const auto entry = answer.media(0);
    const auto media = std::get<const Desc::Media *>(entry);
    require(media->type() == "video" && !media->isRemoved() && media->direction() == Desc::Direction::SendOnly &&
            media->mid() == "synthetic-mid" && media->payloadTypes() == std::vector<int>{videoPt}, "answer added codecs/tracks");
    const auto map = media->rtpMap(videoPt);
    require(map && map->format == "H264" && map->clockRate == 90000 && map->fmtps.size() == 1 &&
            map->fmtps.front().find("packetization-mode=1") != std::string::npos, "answer fmtp not H264 mode 1");
    if (recv.observed->mode.desktop) {
        char profile[64]{};
        std::snprintf(profile,sizeof(profile),"profile-level-id=42e0%02x",recv.observed->mode.level);
        require(map->fmtps.front().find(profile) != std::string::npos, "answer fmtp did not honor receive level");
        require(wire.find("a=rtcp-fb:109 nack\r\n") == std::string::npos && wire.find("rtx/") == std::string::npos,
                "unsafe unbounded NACK/RTX was advertised");
    }
    require(wire.find("a=rtcp-mux\r\n") != std::string::npos && wire.find("0.0.0.0") == std::string::npos,
            "answer missing rtcp-mux or wildcard address");
    const auto port = oneHost(answer);
    require(port != recv.port && wire.find("m=video " + std::to_string(port) + " UDP/TLS/RTP/SAVPF " +
                                          std::to_string(videoPt) + "\r\n") != std::string::npos,
            "no independently bound RTP port");
    return port;
}

void receive(const wchar_t *exe, Mode mode, bool mdnsOnly) {
    Receiver recv(mode);
    Child child(exe, mode);
    const auto sdp = mdnsOnly ? hideCandidate(recv.sdp, recv.port) : recv.sdp;
    const auto filtered = probe::sanitizeOffer(sdp, localIp,
        mode.desktop ? std::optional{probe::kLoopbackSource} : std::nullopt, {mode.format.fps,mode.format.bitrate});
    require((filtered.sdp.find("a=candidate:") == std::string::npos) == mdnsOnly &&
            filtered.sdp.find(".local") == std::string::npos, "fixture candidate filtering");
    child.offer(sdp);
    child.waitAnswer();
    const auto childPort = validateAnswer(recv, child.answer);
    verifyUdpOwnership(child.pid(), childPort, true);
    verifyUdpOwnership(GetCurrentProcessId(), recv.port, true);
    recv.pc.setRemoteDescription(Desc(child.answer, Desc::Type::Answer));
    const auto &seen = *recv.observed;
    const auto until = Clock::now() + 8s;
    const auto wanted = mode.desktop ? std::max(61u,mode.format.fps*2+1) : 31u;
    bool requested = false;
    unsigned controlStage=0;
    while (Clock::now() < until && seen.frames < wanted) {
        child.pump();
        if (!child.ended.empty()) throw std::runtime_error("child ended during RTP: " + child.ended);
        if (seen.frames >= 7 && !requested) {
            requested = recv.track->requestKeyframe();
            require(requested, "loopback receive-only PLI unavailable");
        }
        if (mode.protocol2) {
            if (seen.frames >= 10 && controlStage == 0) {
                child.send("RATE 1 2000000\nKEYFRAME\n"); controlStage=1;
            } else if (child.configRevision==1 && controlStage==1) {
                require(child.configBitrate==2'000'000,"RATE did not adopt exact2M");
                child.send("RATE 2 30000000\n"); controlStage=2;
            } else if (child.rejectedRevision==2 && controlStage==2) {
                child.send("RATE 3 8000000\n");controlStage=3;
            }
        }
        std::this_thread::sleep_for(10ms);
    }
    if (mode.protocol2) require(child.engineSeen && child.configRevision==3 && child.configBitrate==8'000'000 && child.rejectedRevision==2 &&
        child.metrics>0 && child.lastEncodedBytes>0 && child.lastSentBytes>0,"live RATE/REJECT/METRIC sequence missing");
    require((!mode.desktop || seen.irregularIntervals > 0), "desktop RTP timestamps were fabricated as uniform emitted-frame intervals");
    require(seen.bad == 0 && seen.frames >= wanted && seen.idrs >= 3 && seen.sps >= seen.idrs &&
            seen.packets >= seen.frames && seen.fragments > 0 && seen.rtcp > 0 && seen.bytes > 4096,
            "expected progressing H264 VCL with exact SPS dimensions, IDRs, intact RTP and RTCP");
    rtc::Candidate local, remote;
    require(probe::privatePair(recv.pc, {localIp, localIp}, recv.port) &&
            recv.pc.getSelectedCandidatePair(&local, &remote) && remote.port() == childPort,
            "selected media pair escaped the two independently bound IPv4 loopback sockets");
    verifyUdpOwnership(child.pid(), childPort, true);
    if (mdnsOnly) child.eof();
    else child.send("STOP\n");
    child.waitEnd("stopped", 0);
    verifyUdpOwnership(child.pid(), childPort, false);
    require(child.connected && child.encoded >= wanted && child.submitted >= wanted &&
            (!mode.desktop || (child.captured >= wanted && child.stats >= 3)), "child STAT missing media progress");
    recv.pc.close();
    std::printf("loopback %ux%u/%u %s: PT=%u RTP=%u bytes=%u VCL=%u IDR=%u SPS=%u FU-A=%u RTCP=%u STAT=%u/%u/%u END=stopped; AF_INET endpoints verified\n",
                mode.format.width, mode.format.height, mode.format.fps,
                mdnsOnly ? "mDNS omitted / peer-reflexive / EOF" : "numeric host / STOP",
                videoPt, seen.packets.load(), seen.bytes.load(), seen.frames.load(), seen.idrs.load(), seen.sps.load(),
                seen.fragments.load(), seen.rtcp.load(), child.captured, child.encoded, child.submitted);
}

void checkInvalidOffers(const wchar_t *exe, Mode mode) {
    using Args = std::initializer_list<const char *>;
    const auto accepted = [](Args args) {
        return probe::parseArguments(static_cast<int>(args.size()), args.begin()).has_value();
    };
    require(accepted({"probe", "--bind", "100.64.3.100", "--peer", "100.127.0.1"}) &&
            !accepted({"probe", "--bind", "100.064.3.100", "--peer", "100.65.0.1"}) &&
            !accepted({"probe", "--bind", "0.0.0.0", "--peer", "100.65.0.1"}) &&
            !accepted({"probe", "--bind", "100.64.0.1", "--peer", "100.64.0.1"}) &&
            !accepted({"probe", "--bind", "100.64.0.1", "--peer", "100.65.0.1", "--loopback-test"}), "endpoint guard");
    { Child child(exe, mode, false); child.waitEnd("internal_error", 1); }
    for (const auto wire : {"OFFER 16385\n"sv, "OFFER 5\nbad!!"sv, "OFFER 4\n\xff!!!"sv, "OFFER 100\nv=0\n"sv}) {
        Child child(exe, mode);
        child.send(wire);
        // For a complete envelope, keep the pipe open: in desktop mode any
        // already-known post-offer EOF intentionally takes precedence as STOP.
        if (!mode.desktop || wire.starts_with("OFFER 100\n")) child.eof();
        child.waitEnd("invalid_offer", 1);
        require(child.answer.empty(), "invalid offer emitted answer");
    }
    if (mode.desktop) {
        Receiver recv(mode);
        Child child(exe, mode);
        child.send("OFFER " + std::to_string(recv.sdp.size()) + "\n" + recv.sdp + "X");
        child.waitEnd("stopped", 0);
        require(child.answer.empty() && child.stats == 0, "trailing bytes did not stop before signaling");
    }
    std::puts("invalid endpoint/envelope/SDP tests passed");
}

void checkCandidatePolicy() {
    Receiver recv;
    auto offer = hideCandidate(recv.sdp, recv.port);
    // Pure parser test only: these never go to SetRemoteDescription.
    offer += "a=candidate:2 1 udp 2122260223 192.0.2.1 55001 typ host\r\n"
             "a=candidate:3 1 udp 2122260223 127.0.0.1 55002 typ srflx raddr 192.0.2.2 rport 10\r\n"
             "a=candidate:4 1 tcp 2122260223 127.0.0.1 55003 typ host tcptype active\r\n"
             "a=candidate:5 2 udp 2122260223 127.0.0.1 55004 typ host\r\n"
             "a=candidate:6 1 udp 2122260223 127.0.0.1 55005 typ host raddr 192.0.2.3\r\n";
    const auto result = probe::sanitizeOffer(offer, localIp);
    require(result.pt == videoPt && result.sdp.find("192.0.2.") == std::string::npos &&
            result.sdp.find("a=candidate:6 1 UDP 2122260223 127.0.0.1 55005 typ host\r\n") != std::string::npos &&
            result.sdp.find("a=candidate:") == result.sdp.rfind("a=candidate:") &&
            result.sdp.find("a=end-of-candidates") == std::string::npos, "native candidate policy regression");
}

void checkTimeout(const wchar_t *exe, Mode mode) {
    Receiver recv(mode);
    Child child(exe, mode);
    child.offer(hideCandidate(recv.sdp, recv.port));
    child.waitAnswer();
    const auto port = validateAnswer(recv, child.answer);
    verifyUdpOwnership(child.pid(), port, true);
    // Never give our answer to the receiver. With no resolved remote candidates,
    // and no incoming check, no candidate pair can be formed.
    const auto start = Clock::now();
    child.waitEnd("ice_timeout", 1, 23s);
    verifyUdpOwnership(child.pid(), port, false);
    require(child.submitted == 0 && !child.connected && (!mode.desktop || (child.encoded == 0 && child.captured == 0)),
            "ICE timeout unexpectedly produced media");
    require(child.stats >= 10, "independent idle heartbeat disappeared");
    std::printf("loopback idle: END=ice_timeout after %lld ms; STAT=%u/%u/%u ticks=%u\n",
                static_cast<long long>(std::chrono::duration_cast<std::chrono::milliseconds>(Clock::now() - start).count()),
                child.captured, child.encoded, child.submitted, child.stats);
}
} // namespace

int wmain(int argc, wchar_t **argv) {
    const bool desktop = argc == 3 && std::wstring_view(argv[2]) == L"--hd";
    const bool profiles = argc == 3 && std::wstring_view(argv[2]) == L"--profiles";
    if (argc != 2 && !desktop && !profiles) return 2;
    int code = 0;
    try {
        const auto numeric = desktop ? kFullHd : kLegacy, mdns = desktop ? kHd : kLegacy;
        rtc::InitLogger(rtc::LogLevel::None);
        rtc::SetThreadPoolSize(4);
        if (profiles) {
            receive(argv[1],{{1920,1080,30,2'000'000},40,true,true,false},false);
            receive(argv[1],{{1920,1080,30,30'000'000},41,true,true,false},true);
            receive(argv[1],{{1280,720,60,8'000'000},32,true,true,false},false);
            receive(argv[1],{{1280,720,90,8'000'000},42,true,true,false},false);
            receive(argv[1],{{1280,720,144,8'000'000},42,true,true,false},false);
            receive(argv[1],{{1920,1080,30,8'000'000},40,true,true,true},true);
        } else {
        checkInvalidOffers(argv[1], numeric);
        checkCandidatePolicy();
        receive(argv[1], numeric, false);
        receive(argv[1], mdns, true);
        checkTimeout(argv[1], numeric);
        }
    } catch (const std::exception &error) {
        std::fprintf(stderr, "loopback test: %s\n", error.what());
        code = 1;
    }
    auto done = rtc::Cleanup();
    if (done.valid()) done.wait();
    return code;
}
