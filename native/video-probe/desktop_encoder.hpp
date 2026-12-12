#pragma once
#include "h264_encoder.hpp"
#include "sdp_policy.hpp"
#include <functional>

namespace probe {
struct SourceRefresh { unsigned numerator, denominator; };
constexpr bool sourceAllowsFps(SourceRefresh refresh, unsigned fps) {
    return refresh.denominator && std::uint64_t(refresh.numerator) >= std::uint64_t(fps)*refresh.denominator;
}

// Exact-format facade. Hardware is selected only using the already verified
// physical source LUID, never the default GPU; software fallback is <=30 only.
class DesktopEncoder final {
public:
    static std::unique_ptr<DesktopEncoder> software(VideoFormat format,unsigned level);
    static std::unique_ptr<DesktopEncoder> physical(VideoFormat format,unsigned level,std::uint64_t sourceLuid,
        SourceRefresh refresh,const std::function<bool()> &cancelled);
    ~DesktopEncoder();
    std::unique_ptr<DesktopEncoder> rebuild(VideoFormat format) const;
    std::vector<AccessUnit> encodeNv12At(std::span<const std::uint8_t> pixels,std::uint32_t index,
        std::int64_t pts,bool idr,bool awaitFirstOutput=false);
    const char *engine() const noexcept;
private:
    struct Impl;
    std::unique_ptr<Impl> impl_;
    explicit DesktopEncoder(std::unique_ptr<Impl> impl);
};
} // namespace probe
