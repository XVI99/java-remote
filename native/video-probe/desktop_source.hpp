#pragma once

#include "sdp_policy.hpp"
#include "desktop_encoder.hpp"

#include <span>

namespace probe {

struct MonitorSpec {
    std::uintptr_t handle;
    std::string device;
    std::int32_t x, y;
    SourceSize size;
};

struct DesktopOptions {
    Endpoints endpoints;
    std::optional<MonitorSpec> monitor; // empty exclusively for explicit loopback
    DesktopPreset preset{};
    bool protocol2 = false;
};

std::optional<DesktopOptions> parseDesktopArguments(int argc, const char *const *argv);

struct DisplayChanged : std::runtime_error { using std::runtime_error::runtime_error; };
struct CaptureError : std::runtime_error { using std::runtime_error::runtime_error; };

class DesktopCapture final {
public:
    DesktopCapture(const MonitorSpec &monitor, VideoFormat format);
    ~DesktopCapture();
    DesktopCapture(const DesktopCapture &) = delete;
    DesktopCapture &operator=(const DesktopCapture &) = delete;

    // Fresh desktop/pointer update => writes NV12. Timeout => leaves it unchanged.
    bool grab(std::span<std::uint8_t> nv12);
    void verifyLive();
    std::uint64_t adapterLuid() const;
    SourceRefresh refreshRate() const;

private:
    struct Impl;
    std::unique_ptr<Impl> impl_;
};

} // namespace probe
