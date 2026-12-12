#include "sdp_policy.hpp"
#include "h264_encoder.hpp"

#include <algorithm>
#include <array>
#include <charconv>
#include <set>
#include <utility>
#include <vector>

namespace probe {
namespace {
using namespace std::string_view_literals;
using View = std::string_view;

View trim(View text) {
    const auto first = text.find_first_not_of(" \t");
    if (first == View::npos) return {};
    return text.substr(first, text.find_last_not_of(" \t") - first + 1);
}

std::vector<View> words(View line) {
    std::vector<View> out;
    while (!(line = trim(line)).empty()) {
        const auto end = line.find_first_of(" \t");
        out.push_back(line.substr(0, end));
        if (end == View::npos) break;
        line.remove_prefix(end + 1);
    }
    return out;
}

char lower(char c) { return c >= 'A' && c <= 'Z' ? static_cast<char>(c + ('a' - 'A')) : c; }
bool iequals(View a, View b) {
    return a.size() == b.size() && std::equal(a.begin(), a.end(), b.begin(),
                                            [](char l, char r) { return lower(l) == lower(r); });
}

bool alnum(char c) {
    return (c >= '0' && c <= '9') || (lower(c) >= 'a' && lower(c) <= 'z');
}
bool hex(char c) { return (c >= '0' && c <= '9') || (lower(c) >= 'a' && lower(c) <= 'f'); }

std::optional<unsigned> number(View text, unsigned max, int base = 10) {
    unsigned n = 0;
    if (text.empty()) return std::nullopt;
    const auto end = text.data() + text.size();
    const auto result = std::from_chars(text.data(), end, n, base);
    if (result.ec != std::errc{} || result.ptr != end || n > max) return std::nullopt;
    return n;
}

bool isTailnet(View text) {
    std::array<unsigned, 4> octets{};
    for (std::size_t i = 0; i < octets.size(); ++i) {
        const auto dot = text.find('.');
        const auto part = text.substr(0, dot);
        const auto octet = number(part, 255);
        if ((dot == View::npos) != (i + 1 == octets.size()) || !octet ||
            (part.size() > 1 && part.front() == '0')) return false;
        octets[i] = *octet;
        if (dot != View::npos) text.remove_prefix(dot + 1);
    }
    return octets[0] == 100 && (octets[1] & 0xc0u) == 64u;
}

struct HostCandidate {
    View foundation;
    unsigned priority;
    std::uint16_t port;
};

std::optional<HostCandidate> candidateFields(View line, View address) {
    if (!line.starts_with("a=candidate:")) return std::nullopt;
    const auto f = words(line.substr("a=candidate:"sv.size()));
    if (f.size() < 8 || f[0].empty() || f[0].size() > 32 ||
        !std::all_of(f[0].begin(), f[0].end(), [](char c) {
            return alnum(c) || c == '+' || c == '/' || c == '_' || c == '-';
        }) || f[1] != "1" || !iequals(f[2], "udp") || f[4] != address ||
        f[6] != "typ" || !iequals(f[7], "host")) return std::nullopt;
    const auto priority = number(f[3], UINT32_MAX);
    const auto port = number(f[5], UINT16_MAX);
    if (!priority || *priority == 0 || !port || *port < 1024) return std::nullopt;
    return HostCandidate{f[0], *priority, static_cast<std::uint16_t>(*port)};
}

bool iceCredential(View text, std::size_t min) {
    return text.size() >= min && text.size() <= 256 &&
           std::all_of(text.begin(), text.end(), [](char c) { return alnum(c) || c == '+' || c == '/'; });
}

bool sha256(View text) {
    if (text.size() != 95) return false;
    for (std::size_t i = 0; i < text.size(); ++i)
        if (i % 3 == 2 ? text[i] != ':' : !hex(text[i])) return false;
    return true;
}

void remember(View &slot, View field) {
    if (!slot.empty() && slot != field) throw InvalidOffer{};
    slot = field;
}

struct Fmtp {
    View profile;
    unsigned level;
    bool asymmetry;
    AvcLimits explicitCaps; // Never use fmtp extensions to raise the offered level.
};

std::optional<Fmtp> compatibleFmtp(View fmtp, bool desktop) {
    View mode, profile, asymmetry, fs, mbps, br;
    const auto assign = [](View &slot, View value) {
        if (!slot.empty() || value.empty()) return false;
        slot = value;
        return true;
    };
    while (!fmtp.empty()) {
        const auto semicolon = fmtp.find(';');
        const auto field = fmtp.substr(0, semicolon);
        const auto eq = field.find('=');
        if (eq != View::npos) {
            const auto name = trim(field.substr(0, eq));
            const auto value = trim(field.substr(eq + 1));
            if (iequals(name, "packetization-mode") && !assign(mode, value)) return std::nullopt;
            if (iequals(name, "profile-level-id") && !assign(profile, value)) return std::nullopt;
            if (iequals(name, "level-asymmetry-allowed") && !assign(asymmetry, value)) return std::nullopt;
            if (desktop && ((iequals(name, "max-fs") && !assign(fs, value)) ||
                            (iequals(name, "max-mbps") && !assign(mbps, value)) ||
                            (iequals(name, "max-br") && !assign(br, value)))) return std::nullopt;
        } else if (desktop && (iequals(trim(field), "max-fs") || iequals(trim(field), "max-mbps") ||
                               iequals(trim(field), "max-br"))) {
            return std::nullopt;
        }
        if (semicolon == View::npos) break;
        fmtp.remove_prefix(semicolon + 1);
    }
    if (mode != "1" || (!asymmetry.empty() && asymmetry != "0" && asymmetry != "1")) return std::nullopt;
    // Legacy WebRTC default when profile-level-id is omitted. Mode 1 must still be explicit.
    if (profile.empty()) profile = "42e01f";
    if (profile.size() != 6 || !std::all_of(profile.begin(), profile.end(), hex)) return std::nullopt;
    const auto profileId = *number(profile.substr(0, 2), 255, 16);
    const auto constraints = *number(profile.substr(2, 2), 255, 16);
    const auto levelId = *number(profile.substr(4, 2), 255, 16);
    const bool constrained = (profileId == 0x42 && (constraints & 0x4f) == 0x40) ||
                             (profileId == 0x4d && (constraints & 0x8f) == 0x80) ||
                             (profileId == 0x58 && (constraints & 0xcf) == 0xc0);
    constexpr std::array levels{22u, 30u, 31u, 32u, 40u, 41u, 42u, 50u, 51u, 52u, 60u, 61u, 62u};
    if (!constrained || std::find(levels.begin(), levels.end(), levelId) == levels.end())
        return std::nullopt;
    constexpr auto unlimited = UINT32_MAX;
    const auto maxFs = fs.empty() ? unlimited : number(fs, unlimited).value_or(0);
    const auto maxMbps = mbps.empty() ? unlimited : number(mbps, unlimited).value_or(0);
    const auto maxBr = br.empty() ? unlimited : number(br, unlimited).value_or(0);
    if (maxFs == 0 || maxMbps == 0 || maxBr == 0) return std::nullopt;
    return Fmtp{profile, std::min(levelId, desktop ? kMaxDesktopH264Level : kMaxH264Level), asymmetry == "1",
                {maxFs, maxMbps, maxBr}};
}

std::optional<std::pair<VideoFormat, unsigned>> desktopFormat(SourceSize source, const Fmtp &fmtp, DesktopPreset preset, bool hardwareEnvelope) {
    if (!validDesktopPreset(preset)) throw UnsupportedPreset("Invalid FPS or bitrate");
    // Preserve the complete source aspect; lower resolution envelopes are explicit
    // existing fit policy, never a hidden FPS/bitrate substitution or a crop.
    constexpr std::array envelopes{SourceSize{1920, 1080}, SourceSize{1280, 720}};
    for (const auto envelope : envelopes) {
        if (hardwareEnvelope && envelope.width > 1280) continue;
        const auto size = fitDesktop(source, envelope);
        const VideoFormat f{size.width, size.height, preset.fps, preset.bitrate};
        if (f.width < kMinDesktopEdge || f.height < kMinDesktopEdge ||
            f.macroblocks() > fmtp.explicitCaps.fs ||
            std::uint64_t(f.macroblocks()) * f.fps > fmtp.explicitCaps.mbps ||
            f.bitrate > std::uint64_t(fmtp.explicitCaps.kbps) * 1000) continue;
        for (const unsigned level : {30u, 31u, 32u, 40u, 41u, 42u})
            if (level <= fmtp.level && fitsLevel(f, level)) return {{f, level}};
    }
    return std::nullopt;
}

std::string formatParameters(View profile, bool asymmetry) {
    return "packetization-mode=1;profile-level-id=" + std::string(profile) +
           ";level-asymmetry-allowed=" + (asymmetry ? "1" : "0");
}

std::string answerProfile(unsigned level) {
    constexpr std::string_view digits = "0123456789abcdef";
    return std::string("42e0") + digits[level >> 4] + digits[level & 15];
}

bool numericUdp(const rtc::Candidate &candidate, View ip) {
    return candidate.isResolved() && candidate.family() == rtc::Candidate::Family::Ipv4 &&
           candidate.transportType() == rtc::Candidate::TransportType::Udp &&
           candidate.address().value_or("") == ip && candidate.port().value_or(0) >= 1024;
}
} // namespace

bool validEndpoints(View bind, View peer, bool loopback) {
    return loopback ? bind == "127.0.0.1" && peer == "127.0.0.1"
                    : bind != peer && isTailnet(bind) && isTailnet(peer);
}

std::optional<Endpoints> parseArguments(int argc, const char *const *argv) {
    View bind, peer;
    bool loopback = false;
    for (int i = 1; i < argc; ++i) {
        const View option(argv[i]);
        if (option == "--loopback-test" && !loopback) loopback = true;
        else if (option == "--bind" && bind.empty() && i + 1 < argc) bind = argv[++i];
        else if (option == "--peer" && peer.empty() && i + 1 < argc) peer = argv[++i];
        else return std::nullopt;
    }
    if (argc != (loopback ? 6 : 5)) return std::nullopt;
    if (!validEndpoints(bind, peer, loopback)) return std::nullopt;
    return Endpoints{std::string(bind), std::string(peer)};
}

bool asciiSdp(View bytes) {
    return !bytes.empty() && bytes.size() <= kMaxSdp &&
           std::all_of(bytes.begin(), bytes.end(), [](char c) {
               return (c >= ' ' && c <= '~') || c == '\t' || c == '\r' || c == '\n';
           });
}

Offer sanitizeOffer(View wire, View peer, std::optional<SourceSize> desktop, DesktopPreset preset, bool hardwareEnvelope) {
    if (wire.size() < 32 || !asciiSdp(wire)) throw InvalidOffer{};
    std::array<View, 128> maps{}, formats{};
    std::array<bool, 128> plis{}, firs{}, declared{};
    View mid, ufrag, pwd, fingerprint, bundle;
    std::vector<unsigned> payloads;
    std::string candidates;
    std::set<std::uint16_t> uniquePorts;
    bool video = false, recv = false, mux = false, setup = false, allPli = false, allFir = false;
    unsigned lines = 0, candidateLines = 0;
    while (!wire.empty()) {
        const auto eol = wire.find('\n');
        auto line = wire.substr(0, eol);
        wire = eol == View::npos ? View{} : wire.substr(eol + 1);
        if (line.ends_with('\r')) line.remove_suffix(1);
        if (++lines > 256 || line.size() > 1024 || line.find('\r') != View::npos)
            throw InvalidOffer{};
        if (lines == 1 && line != "v=0") throw InvalidOffer{};
        line = trim(line);
        const auto attr = [&](View name) { return line.substr(name.size()); };
        if (line.starts_with("m=")) {
            if (video) throw InvalidOffer{};
            const auto parts = words(line);
            if (parts.size() < 4 || parts.size() > 67 || parts[0] != "m=video" ||
                !number(parts[1], UINT16_MAX).value_or(0) || parts[2] != "UDP/TLS/RTP/SAVPF")
                throw InvalidOffer{};
            video = true;
            for (std::size_t i = 3; i < parts.size(); ++i) {
                const auto pt = number(parts[i], 127);
                if (!pt || declared[*pt]) throw InvalidOffer{};
                declared[*pt] = true;
                payloads.push_back(*pt);
            }
        } else if (line == "a=recvonly") {
            if (!video || recv) throw InvalidOffer{};
            recv = true;
        } else if (line == "a=ice-lite" || line == "a=sendonly" || line == "a=sendrecv" || line == "a=inactive") {
            throw InvalidOffer{};
        } else if (line == "a=rtcp-mux") {
            if (!video || mux) throw InvalidOffer{};
            mux = true;
        } else if (line.starts_with("a=mid:")) {
            if (!video || !mid.empty()) throw InvalidOffer{};
            mid = attr("a=mid:");
            if (mid.empty() || mid.size() > 32 || !std::all_of(mid.begin(), mid.end(), [](char c) {
                return alnum(c) || c == '_' || c == '-';
            })) throw InvalidOffer{};
        } else if (line.starts_with("a=group:BUNDLE ")) {
            remember(bundle, trim(attr("a=group:BUNDLE ")));
        } else if (line.starts_with("a=setup:")) {
            if (line != "a=setup:actpass") throw InvalidOffer{};
            setup = true;
        } else if (line.starts_with("a=ice-ufrag:")) {
            const auto value = attr("a=ice-ufrag:");
            if (!iceCredential(value, 4)) throw InvalidOffer{};
            remember(ufrag, value);
        } else if (line.starts_with("a=ice-pwd:")) {
            const auto value = attr("a=ice-pwd:");
            if (!iceCredential(value, 22)) throw InvalidOffer{};
            remember(pwd, value);
        } else if (line.starts_with("a=fingerprint:")) {
            const auto parts = words(attr("a=fingerprint:"));
            if (parts.size() == 2 && iequals(parts[0], "sha-256")) {
                if (!sha256(parts[1])) throw InvalidOffer{};
                remember(fingerprint, parts[1]);
            }
        } else if (line.starts_with("a=candidate:")) {
            if (++candidateLines > 32) throw InvalidOffer{};
            const auto c = candidateFields(line, peer);
            if (video && c && uniquePorts.insert(c->port).second) {
                if (uniquePorts.size() > 8) throw InvalidOffer{};
                candidates += "a=candidate:" + std::string(c->foundation) + " 1 UDP " +
                              std::to_string(c->priority) + " " + std::string(peer) + " " +
                              std::to_string(c->port) + " typ host\r\n";
            }
            // All mDNS, foreign IP, relay, srflx, TCP and extra candidate fields are discarded.
        } else if (line.starts_with("a=rtpmap:") || line.starts_with("a=fmtp:") ||
                   line.starts_with("a=rtcp-fb:")) {
            if (!video) continue;
            const auto colon = line.find(':');
            const auto sep = line.find_first_of(" \t", colon + 1);
            if (sep == View::npos) continue;
            const auto id = line.substr(colon + 1, sep - colon - 1);
            const auto value = trim(line.substr(sep + 1));
            const bool feedback = line.starts_with("a=rtcp-fb:");
            if (feedback && id == "*") {
                allPli |= value == "nack pli";
                allFir |= value == "ccm fir";
                continue;
            }
            const auto pt = number(id, 127);
            if (!pt || !declared[*pt] || value.empty()) continue;
            if (feedback) {
                plis[*pt] |= value == "nack pli";
                firs[*pt] |= value == "ccm fir";
            } else {
                remember(line.starts_with("a=rtpmap:") ? maps[*pt] : formats[*pt], value);
            }
        }
        // Never pass through any other attributes or addresses (including end-of-candidates).
    }
    if (!video || !recv || !mux || !setup || mid.empty() || ufrag.empty() || pwd.empty() || fingerprint.empty() ||
        (!bundle.empty() && bundle != mid)) throw InvalidOffer{};

    std::optional<Offer> best;
    bool compatibleCodec = false;
    for (const auto pt : payloads) {
        if (pt < 96 || !iequals(maps[pt], "H264/90000")) continue;
        const auto fmtp = compatibleFmtp(formats[pt], desktop.has_value());
        if (!fmtp) continue;
        compatibleCodec = true;
        auto format = kSyntheticFormat;
        auto level = fmtp->level;
        if (desktop) {
            const auto chosen = desktopFormat(*desktop, *fmtp, preset, hardwareEnvelope);
            if (!chosen) continue;
            format = chosen->first;
            level = chosen->second;
            if (best && best->format.width * best->format.height >= format.width * format.height) continue;
        }
        const bool pli = allPli || plis[pt], fir = allFir || firs[pt];
        const auto payload = std::to_string(pt);
        std::string sdp = "v=0\r\no=- 1 0 IN IP4 127.0.0.1\r\ns=-\r\nt=0 0\r\n";
        if (!bundle.empty()) sdp += "a=group:BUNDLE " + std::string(mid) + "\r\n";
        sdp += "a=ice-options:trickle\r\nm=video 9 UDP/TLS/RTP/SAVPF " + payload +
               "\r\nc=IN IP4 0.0.0.0\r\na=mid:" + std::string(mid) +
               "\r\na=recvonly\r\na=rtcp-mux\r\na=setup:actpass\r\na=ice-ufrag:" + std::string(ufrag) +
               "\r\na=ice-pwd:" + std::string(pwd) + "\r\na=fingerprint:sha-256 " + std::string(fingerprint) +
               "\r\na=rtpmap:" + payload + " H264/90000\r\na=fmtp:" + payload + " " +
               formatParameters(fmtp->profile, fmtp->asymmetry) + "\r\n";
        if (pli) sdp += "a=rtcp-fb:" + payload + " nack pli\r\n";
        if (fir) sdp += "a=rtcp-fb:" + payload + " ccm fir\r\n";
        sdp += candidates;
        best = Offer{std::move(sdp), std::string(mid), formatParameters(answerProfile(level), fmtp->asymmetry),
                     static_cast<std::uint8_t>(pt), level, pli, fir, !bundle.empty(), format, static_cast<unsigned>(std::min<std::uint64_t>(
                         {kMaxDesktopBitrate, std::uint64_t(avcLimits(level).kbps) * 1000,
                          std::uint64_t(fmtp->explicitCaps.kbps) * 1000}))};
        if (!desktop) break;
    }
    if (best) return std::move(*best);
    if (desktop && compatibleCodec) throw UnsupportedPreset("Receiver H264 level or explicit caps reject exact preset");
    throw InvalidOffer{};
}

rtc::Configuration privateIce(std::string bind) {
    rtc::Configuration config;
    config.bindAddress = std::move(bind);
    config.disableAutoNegotiation = true;
    config.disableAutoGathering = true;
    config.enableIceTcp = false;
    config.enableIceUdpMux = false; // one independently bound media socket per peer
    config.disableFingerprintVerification = false;
    config.mtu = 1200;
    return config;
}

std::optional<std::uint16_t> hostCandidate(View line, View address) {
    if (const auto candidate = candidateFields(line, address)) return candidate->port;
    return std::nullopt;
}

std::optional<std::uint16_t> privatePeerPort(rtc::PeerConnection &pc, const Endpoints &endpoints,
                                             std::uint16_t localPort) {
    rtc::Candidate local, remote;
    if (!pc.getSelectedCandidatePair(&local, &remote) ||
        !numericUdp(local, endpoints.bind) || local.port() != localPort ||
        local.type() != rtc::Candidate::Type::Host || !numericUdp(remote, endpoints.peer) ||
        (remote.type() != rtc::Candidate::Type::Host && remote.type() != rtc::Candidate::Type::PeerReflexive))
        return std::nullopt;
    return remote.port();
}

bool privatePair(rtc::PeerConnection &pc, const Endpoints &endpoints, std::uint16_t port) {
    return privatePeerPort(pc, endpoints, port).has_value();
}

} // namespace probe
