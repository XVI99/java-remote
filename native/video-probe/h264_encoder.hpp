#pragma once

#include "video_format.hpp"

#include <cstdint>
#include <memory>
#include <optional>
#include <span>
#include <stdexcept>
#include <vector>

namespace probe {

inline constexpr unsigned kWidth = kSyntheticFormat.width;
inline constexpr unsigned kHeight = kSyntheticFormat.height;
inline constexpr unsigned kFps = kSyntheticFormat.fps;
inline constexpr unsigned kGopFrames = kFps;
inline constexpr unsigned kMaxH264Level = 31;
inline constexpr unsigned kMinH264Level = 22;
inline constexpr unsigned kRtpTicksPerFrame = 90000 / kFps;
inline constexpr std::int64_t kMfTimebase = 10000000;

struct EncoderError : std::runtime_error {
    using std::runtime_error::runtime_error;
};

struct AccessUnit {
    std::vector<std::uint8_t> bytes;
    std::uint32_t index;
    bool idr;
    std::int64_t pts = 0; // original monotonic capture PTS in 100-ns MF ticks
};

// Calling thread owns MF/COM for the encoder and all its samples.
class MfRuntime final {
public:
    MfRuntime();
    ~MfRuntime();
    MfRuntime(const MfRuntime &) = delete;
    MfRuntime &operator=(const MfRuntime &) = delete;
};

class H264Encoder final {
public:
    explicit H264Encoder(unsigned level = kMaxH264Level);
    H264Encoder(VideoFormat format, unsigned level);
    // Exercise the exact configured MFT with in-memory NV12 only; no platform capture.
    // Use a fresh encoder for live frames so preflight content is never sent.
    static void verifyDesktopPreset(VideoFormat format, unsigned level);
    ~H264Encoder();
    H264Encoder(const H264Encoder &) = delete;
    H264Encoder &operator=(const H264Encoder &) = delete;

    std::vector<AccessUnit> encode(std::uint32_t index, bool requestIdr); // legacy synthetic card
    std::vector<AccessUnit> encodeNv12(std::span<const std::uint8_t> pixels, std::uint32_t index, bool requestIdr);
    std::vector<AccessUnit> encodeNv12At(std::span<const std::uint8_t> pixels, std::uint32_t index,
                                       std::int64_t pts, bool requestIdr);

private:
    std::vector<AccessUnit> encodeFrame(std::span<const std::uint8_t> pixels, std::uint32_t index, std::int64_t pts, bool requestIdr);
    struct Impl;
    std::unique_ptr<Impl> impl_;
};

std::vector<std::span<const std::uint8_t>> annexBNals(std::span<const std::uint8_t> bytes);
// Visible, progressive 4:2:0 size from a baseline SPS (H.264 right/bottom coding padding removed).
std::optional<SourceSize> avcSpsSize(std::span<const std::uint8_t> sps);

} // namespace probe
