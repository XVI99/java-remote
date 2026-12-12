#pragma once

#include <algorithm>
#include <cstddef>
#include <cstdint>

namespace probe {

struct VideoFormat {
    unsigned width, height, fps, bitrate;
    bool operator==(const VideoFormat &) const = default;

    constexpr std::size_t nv12Bytes() const { return std::size_t(width) * height * 3 / 2; }
    constexpr unsigned macroblocksWide() const { return (width + 15) / 16; }
    constexpr unsigned macroblocksHigh() const { return (height + 15) / 16; }
    constexpr unsigned macroblocks() const { return macroblocksWide() * macroblocksHigh(); }
    constexpr unsigned rtpTicksPerFrame() const { return 90'000 / fps; }
};

struct SourceSize { unsigned width, height; };
struct DesktopPreset {
    unsigned fps = 30;
    unsigned bitrate = 8'000'000;
    bool operator==(const DesktopPreset &) const = default;
};

inline constexpr VideoFormat kSyntheticFormat{640, 360, 15, 600'000};
inline constexpr unsigned kMinDesktopBitrate = 500'000, kMaxDesktopBitrate = 30'000'000;
inline constexpr unsigned kMaxDesktopH264Level = 42;
inline constexpr unsigned kMinDesktopEdge = 64;
inline constexpr SourceSize kLoopbackSource{1920, 1080};
inline constexpr SourceSize kDesktopFitFloor{640, 360};

constexpr bool validDesktopPreset(DesktopPreset preset) {
    return (preset.fps == 30 || preset.fps == 60 || preset.fps == 90 || preset.fps == 144) &&
           preset.bitrate >= kMinDesktopBitrate && preset.bitrate <= kMaxDesktopBitrate;
}

// H.264 Annex A Table A-1 (constrained-baseline VCL bitrate in kbit/s).
// Key 9 denotes level 1b (level_idc 11 with constraint_set3_flag for this profile).
struct AvcLimits { unsigned fs, mbps, kbps; };
constexpr AvcLimits avcLimits(unsigned level) {
    switch (level) {
    case 9:  return {99, 1485, 128};
    case 10: return {99, 1485, 64};
    case 11: return {396, 3000, 192};
    case 12: return {396, 6000, 384};
    case 13: return {396, 11'880, 768};
    case 20: return {396, 11'880, 2000};
    case 21: return {792, 19'800, 4000};
    case 22: return {1620, 20'250, 4000};
    case 30: return {1620, 40'500, 10'000};
    case 31: return {3600, 108'000, 14'000};
    case 32: return {5120, 216'000, 20'000};
    case 40: return {8192, 245'760, 20'000};
    case 41: return {8192, 245'760, 50'000};
    case 42: return {8704, 522'240, 50'000};
    default: return {};
    }
}

constexpr bool fitsLevel(VideoFormat f, unsigned level) {
    const auto [fs, mbps, kbps] = avcLimits(level);
    const std::uint64_t w = f.macroblocksWide(), h = f.macroblocksHigh();
    return w && h && f.fps && f.bitrate && w * h <= fs && w * h * f.fps <= mbps &&
           f.bitrate <= 1000ull * kbps && w * w <= 8u * fs && h * h <= 8u * fs;
}

// Map the whole source to an even, square-pixel output without upscaling.
// Round the non-limiting axis to its nearest even pixel (at most one pixel
// of aspect rounding except for extremely thin sources). No crop or padding.
constexpr SourceSize fitDesktop(SourceSize source, SourceSize envelope) {
    if (source.width < 2 || source.height < 2 || envelope.width < 2 || envelope.height < 2) return {};
    unsigned w = std::min(source.width, envelope.width) & ~1u;
    unsigned h = std::min(source.height, envelope.height) & ~1u;
    const auto roundEven = [](std::uint64_t numerator, unsigned denominator) {
        return static_cast<unsigned>((numerator + denominator) / (2ull * denominator) * 2);
    };
    if (std::uint64_t(w) * source.height <= std::uint64_t(h) * source.width)
        h = std::clamp(roundEven(std::uint64_t(w) * source.height, source.width), 2u, h);
    else
        w = std::clamp(roundEven(std::uint64_t(h) * source.width, source.height), 2u, w);
    return {w, h};
}

// Absolute rational sample time; differences alternate as needed rather than
// truncating every duration (e.g. 69,444/69,445 100-ns ticks at 144 fps).
constexpr std::int64_t frameTime(std::uint32_t index, unsigned fps, std::int64_t timebase) {
    return std::int64_t(index) * timebase / fps;
}

} // namespace probe
