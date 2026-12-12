#pragma once

#include "video_format.hpp"

#include <rtc/rtc.hpp>

#include <cstdint>
#include <optional>
#include <stdexcept>
#include <string>
#include <string_view>

namespace probe {

inline constexpr std::size_t kMaxSdp = 16384;

struct InvalidOffer : std::runtime_error {
    InvalidOffer() : std::runtime_error("Invalid receive-only H264 offer") {}
};

struct UnsupportedPreset : std::runtime_error {
    using std::runtime_error::runtime_error;
};

struct Endpoints {
    std::string bind;
    std::string peer;
};

struct Offer {
    std::string sdp; // reconstructed, not the original wire input
    std::string mid;
    std::string fmtp;
    std::uint8_t pt;
    unsigned level;
    bool pli;
    bool fir;
    bool bundle;
    VideoFormat format;
    unsigned maxBitrate; // ceiling of negotiated answer level AND original receiver max-br
};

bool validEndpoints(std::string_view bind, std::string_view peer, bool loopback);
std::optional<Endpoints> parseArguments(int argc, const char *const *argv);
bool asciiSdp(std::string_view bytes);
Offer sanitizeOffer(std::string_view wire, std::string_view peer,
                    std::optional<SourceSize> desktop = std::nullopt, DesktopPreset preset = {},
                    bool hardwareEnvelope = false);
rtc::Configuration privateIce(std::string bind);
std::optional<std::uint16_t> hostCandidate(std::string_view line, std::string_view address);
// A peer-reflexive port is allowed only at the authenticated IPv4 address. The
// desktop sender also pins this port as soon as DTLS has connected.
std::optional<std::uint16_t> privatePeerPort(rtc::PeerConnection &pc, const Endpoints &endpoints,
                                             std::uint16_t localPort);
bool privatePair(rtc::PeerConnection &pc, const Endpoints &endpoints, std::uint16_t port);

} // namespace probe
