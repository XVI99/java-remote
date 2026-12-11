#pragma once

#include <cstdint>
#include <memory>
#include <span>
#include <stdexcept>
#include <string>
#include <vector>

// Independent of video-probe. Windows MF/D3D11 only; no capture, network or software encoder fallback.
namespace hardware_encode {
class Error : public std::runtime_error {
public:
    Error(const std::string& stage, std::int32_t result);
    std::int32_t result() const noexcept { return result_; }
private:
    std::int32_t result_;
};

// Construct and destroy on the calling MTA thread; outlives all encoders on that thread.
class Runtime {
public:
    Runtime();
    ~Runtime();
    Runtime(const Runtime&) = delete;
    Runtime& operator=(const Runtime&) = delete;
private:
    bool com_ = false, mf_ = false;
};

struct HardwareTransform {
    std::wstring name, clsid, hardwareUrl;
    bool hasAdapterLuid = false;
    std::uint64_t adapterLuid = 0;
};
struct Adapter {
    std::wstring name;
    std::uint64_t luid;
    std::uint32_t vendorId, deviceId, flags;
};
std::vector<HardwareTransform> enumerateHardwareH264(); // MFT_ENUM_FLAG_HARDWARE, never software.
std::vector<Adapter> enumerateAdapters();

struct Config {
    std::wstring transformClsid; // Must be selected from enumerateHardwareH264().
    std::uint64_t adapterLuid;   // Explicit, exact DXGI LUID. No default adapter or WARP fallback.
    // Runtime backend currently enables exact1280x720 and1152x720 geometries only.
    std::uint32_t width, height, fps, bitrate, level;
    std::uint32_t timeoutMs;     // 1..30000; bounded async event waits, not a vendor-call watchdog.
};
struct EncodedUnit {
    std::vector<std::uint8_t> annexB; // Complete AU; SPS+PPS repeated before every IDR.
    std::int64_t pts100ns;
    bool idr;
};
struct Evidence {
    HardwareTransform transform;
    Adapter adapter;
    bool d3d11Aware = false, asynchronous = false, deviceManagerBound = false;
    bool currentTypesValidated = false, spsValidated = false;
    std::uint32_t currentBitrate = 0, currentFps = 0, currentLevel = 0;
    std::vector<std::string> controls; // Exact optional controls HRESULT/readback evidence.
};
struct Sps {
    std::uint32_t profile, constraints, level, width, height;
};
void validateConfig(const Config& config);
Sps parseBaselineSps(std::span<const std::uint8_t> nal);
std::vector<std::span<const std::uint8_t>> annexBNals(std::span<const std::uint8_t> bytes);

class HardwareH264 {
public:
    explicit HardwareH264(const Config& config);
    ~HardwareH264();
    HardwareH264(const HardwareH264&) = delete;
    HardwareH264& operator=(const HardwareH264&) = delete;
    // Single encoding thread; cancel() alone may be called from another thread.
    // NV12 is tightly packed, Y then interleaved UV, width*height*3/2 bytes.
    // Input timestamps must be strictly increasing. They are never rebuilt from frame counts.
    // A return of zero AUs is buffering, NOT evidence of successful sustained encoding.
    std::vector<EncodedUnit> encodeNv12(std::span<const std::uint8_t> nv12,
                                       std::int64_t pts100ns, bool requestIdr);
    // Non-draining output wait; 0..250ms, returns empty on ordinary timeout without failing.
    // Useful to verify an actual IDR before committing a replacement encoder/configuration.
    std::vector<EncodedUnit> pollOutput(std::uint32_t timeoutMs);
    std::vector<EncodedUnit> drain();
    void cancel() noexcept;
    const Evidence& evidence() const noexcept;
private:
    struct Impl;
    std::unique_ptr<Impl> impl_;
};
} // namespace hardware_encode
