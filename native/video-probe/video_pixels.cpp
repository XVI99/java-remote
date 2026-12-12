#include "video_pixels.hpp"

#include <stdexcept>

namespace probe {
namespace {
using Pixel = std::uint32_t;
constexpr Pixel kRgb = 0x00ffffffu;

unsigned blue(Pixel p) { return p & 255u; }
unsigned green(Pixel p) { return (p >> 8) & 255u; }
unsigned red(Pixel p) { return (p >> 16) & 255u; }

Pixel lerp(Pixel a, Pixel b, unsigned f) {
    // Two independently packed 8-bit components in 16-bit lanes.
    const unsigned g = 256u - f;
    constexpr Pixel rb = 0x00ff00ffu, greenLane = 0x0000ff00u;
    return (((((a & rb) * g + (b & rb) * f) >> 8) & rb) |
            ((((a & greenLane) * g + (b & greenLane) * f) >> 8) & greenLane));
}

std::uint8_t luma(Pixel p) {
    return static_cast<std::uint8_t>(16u + ((47u * red(p) + 157u * green(p) + 16u * blue(p) + 128u) >> 8));
}

void chroma(std::uint8_t *dst, Pixel a, Pixel b, Pixel c, Pixel d) {
    const int r = static_cast<int>(red(a) + red(b) + red(c) + red(d));
    const int g = static_cast<int>(green(a) + green(b) + green(c) + green(d));
    const int blueSum = static_cast<int>(blue(a) + blue(b) + blue(c) + blue(d));
    dst[0] = static_cast<std::uint8_t>(128 + ((-26 * r - 86 * g + 112 * blueSum + 512) >> 10));
    dst[1] = static_cast<std::uint8_t>(128 + ((112 * r - 102 * g - 10 * blueSum + 512) >> 10));
}
} // namespace

std::vector<Nv12Scaler::Axis> Nv12Scaler::axis(unsigned source, unsigned dest) {
    std::vector<Axis> out;
    out.reserve(dest);
    for (unsigned i = 0; i < dest; ++i) {
        // Pixel centers, whole-source transform, clamp only at the source edges.
        auto value = static_cast<std::int64_t>((2ull * i + 1) * source * 128 / dest) - 128;
        value = std::clamp(value, std::int64_t{0}, static_cast<std::int64_t>(source - 1) * 256);
        const auto first = static_cast<unsigned>(value / 256);
        out.push_back({first, std::min(first + 1, source - 1), static_cast<unsigned>(value % 256)});
    }
    return out;
}

Nv12Scaler::Nv12Scaler(SourceSize source, VideoFormat format) : source_(source), format_(format) {
    if (source.width < 2 || source.height < 2 || format.width < 2 || format.height < 2 ||
        format.width > source.width || format.height > source.height || ((format.width | format.height) & 1u))
        throw std::invalid_argument("invalid preview scaler dimensions");
    if (source.width != format.width || source.height != format.height) {
        x_ = axis(source.width, format.width);
        y_ = axis(source.height, format.height);
    }
}

void Nv12Scaler::convert(std::span<const Pixel> bgra, std::size_t pitch, std::span<std::uint8_t> nv12) const {
    if (pitch < source_.width || bgra.size() < source_.width ||
        pitch > (bgra.size() - source_.width) / (source_.height - 1) || nv12.size() != format_.nv12Bytes())
        throw std::invalid_argument("invalid preview scaler buffers");
    const auto w = format_.width, h = format_.height;
    auto *yPlane = nv12.data();
    auto *uvPlane = yPlane + std::size_t(w) * h;
    // Convert each 2x2 block to BT.709 video-range luma and averaged chroma.
    const auto process = [&](auto row) {
        for (unsigned y = 0; y < h; y += 2) {
            const auto top = row(y), bottom = row(y + 1);
            auto *dy = yPlane + std::size_t(y) * w;
            auto *duv = uvPlane + std::size_t(y / 2) * w;
            for (unsigned x = 0; x < w; x += 2) {
                const auto a = top(x), b = top(x + 1), c = bottom(x), d = bottom(x + 1);
                dy[x] = luma(a); dy[x + 1] = luma(b);
                dy[w + x] = luma(c); dy[w + x + 1] = luma(d);
                chroma(duv + x, a, b, c, d);
            }
        }
    };
    if (x_.empty()) {
        process([&](unsigned y) {
            const auto *pixels = bgra.data() + y * pitch;
            return [pixels](unsigned x) { return pixels[x]; };
        });
    } else {
        process([&](unsigned y) {
            const auto [a, b, weight] = y_[y];
            const auto *r0 = bgra.data() + a * pitch;
            const auto *r1 = bgra.data() + b * pitch;
            return [this, r0, r1, weight](unsigned x) {
                const auto [l, r, f] = x_[x];
                return lerp(lerp(r0[l], r0[r], f), lerp(r1[l], r1[r], f), weight);
            };
        });
    }
}

bool PointerShape::set(PointerKind kind, unsigned width, unsigned rows, unsigned pitch,
                       std::span<const std::uint8_t> bytes) {
    clear();
    const bool mono = kind == PointerKind::Mono;
    if (!mono && kind != PointerKind::Color && kind != PointerKind::MaskedColor) return false;
    if (width == 0 || rows == 0 || width > 1024 || rows > 2048 || (mono && (rows & 1))) return false;
    const auto rowBytes = mono ? (width + 7) / 8 : 4 * width;
    if (pitch < rowBytes || std::uint64_t(rows - 1) * pitch + rowBytes > bytes.size()) return false;
    if (kind == PointerKind::MaskedColor) {
        for (unsigned y = 0; y < rows; ++y)
            for (unsigned x = 0; x < width; ++x) {
                const auto a = bytes[std::size_t(y) * pitch + x * 4 + 3];
                if (a != 0 && a != 255) return false;
            }
    }
    kind_ = kind;
    width_ = width;
    height_ = mono ? rows / 2 : rows;
    pitch_ = pitch;
    bytes_.assign(bytes.begin(), bytes.end());
    return true;
}

void PointerShape::blend(std::span<Pixel> pixels, SourceSize size, int left, int top) const {
    if (!valid() || pixels.size() < std::size_t(size.width) * size.height) return;
    const int x0 = std::max(0, left), y0 = std::max(0, top);
    const auto x1 = std::min<std::int64_t>(size.width, std::int64_t(left) + width_);
    const auto y1 = std::min<std::int64_t>(size.height, std::int64_t(top) + height_);
    for (int y = y0; y < y1; ++y) {
        const auto row = std::size_t(y - top) * pitch_;
        for (int x = x0; x < x1; ++x) {
            const auto col = static_cast<unsigned>(x - left);
            auto &dst = pixels[std::size_t(y) * size.width + x];
            if (kind_ == PointerKind::Mono) {
                const auto bit = 0x80u >> (col & 7u);
                const auto andMask = (bytes_[row + col / 8] & bit) ? kRgb : 0u;
                const auto xorMask = (bytes_[row + col / 8 + std::size_t(height_) * pitch_] & bit) ? kRgb : 0u;
                dst = (dst & andMask) ^ xorMask;
            } else {
                const auto p = bytes_.data() + row + col * 4;
                const Pixel src = p[0] | (Pixel(p[1]) << 8) | (Pixel(p[2]) << 16);
                const unsigned a = p[3];
                if (kind_ == PointerKind::MaskedColor) dst = (a ? dst ^ src : src) & kRgb;
                else if (a == 255) dst = src;
                else if (a) {
                    const auto c = [a](unsigned s, unsigned d) { return (s * a + d * (255 - a) + 127) / 255; };
                    dst = c(blue(src), blue(dst)) | (c(green(src), green(dst)) << 8) | (c(red(src), red(dst)) << 16);
                }
            }
        }
    }
}

void paintTestBgra(std::span<Pixel> pixels, SourceSize size, std::uint32_t index) {
    if (size.width < 2 || size.height < 2 || pixels.size() != std::size_t(size.width) * size.height)
        throw std::invalid_argument("invalid synthetic BGRA frame");
    const auto tick = index % 1000;
    for (unsigned y = 0; y < size.height; ++y) {
        auto *row = pixels.data() + std::size_t(y) * size.width;
        for (unsigned x = 0; x < size.width; ++x) {
            const auto shift = x + (y >> 2) + tick * 7;
            const auto stripes = ((shift >> 4) ^ ((y + tick * 3) >> 4)) & 1u;
            row[x] = 0xff000000u | (((shift + y) & 255u) << 16) | (((y + tick * 2) & 255u) << 8) |
                     (((x ^ y) & 127u) + stripes * 128u);
        }
    }
}
// Low-complexity text/window workload, not a photograph or a captured display.
// The gradient/stripe and noise workloads remain separate offline stress tests.
void paintDesktopLikeBgra(std::span<Pixel> pixels, SourceSize size, std::uint32_t index) {
    if (size.width < 2 || size.height < 2 || pixels.size() != std::size_t(size.width) * size.height)
        throw std::invalid_argument("invalid generated desktop frame");
    for (unsigned y=0;y<size.height;++y) for(unsigned x=0;x<size.width;++x) {
        Pixel color = y<40 ? 0x00232c40u : 0x00556070u;
        if (x>size.width/20 && x<size.width*19/20 && y>size.height/12 && y<size.height*11/12)
            color=0x00e8e8e8u;
        if (x>size.width/12 && x<size.width*2/3 && y>size.height/8 && y<size.height*2/3 &&
            y%24<8 && x%11<7 && ((x/11+y/24)%5)!=0) color=0x00333333u;
        const auto left=size.width/5+(index*9)%(std::max(1u,size.width/3));
        if(x>left&&x<left+size.width/6&&y>size.height*3/4&&y<size.height*5/6) color=0x003f8dd1u;
        pixels[std::size_t(y)*size.width+x]=0xff000000u|color;
    }
}

} // namespace probe
