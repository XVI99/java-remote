#pragma once

#include "video_format.hpp"

#include <span>
#include <vector>

namespace probe {

class Nv12Scaler final {
public:
    Nv12Scaler(SourceSize source, VideoFormat format);
    // DXGI BGRA8, 32-bit words in host byte order, pitch in words.
    void convert(std::span<const std::uint32_t> bgra, std::size_t pitch,
                 std::span<std::uint8_t> nv12) const;

private:
    struct Axis { unsigned first, second, weight; };
    static std::vector<Axis> axis(unsigned source, unsigned dest);
    SourceSize source_;
    VideoFormat format_;
    std::vector<Axis> x_, y_;
};

enum class PointerKind { Mono = 1, Color = 2, MaskedColor = 4 }; // DXGI shape types

class PointerShape final {
public:
    bool set(PointerKind kind, unsigned width, unsigned rows, unsigned pitch, std::span<const std::uint8_t> bytes);
    bool valid() const { return !bytes_.empty(); }
    void clear() { bytes_.clear(); }
    void blend(std::span<std::uint32_t> pixels, SourceSize size, int left, int top) const;

private:
    PointerKind kind_{};
    unsigned width_ = 0, height_ = 0, pitch_ = 0;
    std::vector<std::uint8_t> bytes_;
};

// Synthetic (never reads a display): moving texture for the HD codec/RTP tests.
void paintTestBgra(std::span<std::uint32_t> pixels, SourceSize size, std::uint32_t index);
void paintDesktopLikeBgra(std::span<std::uint32_t> pixels, SourceSize size, std::uint32_t index);

} // namespace probe
