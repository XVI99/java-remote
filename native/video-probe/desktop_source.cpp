#include "desktop_source.hpp"
#include "video_pixels.hpp"

#include <windows.h>
#include <d3d11.h>
#include <dxgi1_2.h>
#include <wrl/client.h>

#include <array>
#include <chrono>
#include <cstdio>
#include <cstring>

namespace probe {
namespace {
using Microsoft::WRL::ComPtr;
using Clock = std::chrono::steady_clock;
using namespace std::chrono_literals;

void check(HRESULT hr, const char *stage) {
    if (SUCCEEDED(hr)) return;
    if (hr == DXGI_ERROR_ACCESS_LOST || hr == DXGI_ERROR_SESSION_DISCONNECTED ||
        hr == DXGI_ERROR_MODE_CHANGE_IN_PROGRESS) throw DisplayChanged("DXGI output became unavailable");
    char message[120]{};
    std::snprintf(message, sizeof(message), "%s (0x%08lX)", stage, static_cast<unsigned long>(hr));
    throw CaptureError(message);
}

void requireDisplay(bool ok) {
    if (!ok) throw DisplayChanged("exact physical output or input desktop could not be verified");
}

bool sameLuid(LUID a, LUID b) { return a.LowPart == b.LowPart && a.HighPart == b.HighPart; }

std::wstring name(const wchar_t *data, std::size_t capacity) {
    const auto last = std::find(data, data + capacity, L'\0');
    requireDisplay(last != data && last != data + capacity);
    return {data, last};
}

template<std::size_t N> std::wstring name(const wchar_t (&data)[N]) { return name(data, N); }

bool objectNamed(HANDLE object, const wchar_t *expected) {
    wchar_t data[80]{};
    DWORD bytes = 0;
    return object && GetUserObjectInformationW(object, UOI_NAME, data, sizeof(data), &bytes) &&
           bytes >= sizeof(wchar_t) && bytes <= sizeof(data) &&
           CompareStringOrdinal(data, static_cast<int>(name(data).size()), expected, -1, TRUE) == CSTR_EQUAL;
}

void requireInputDesktop() {
    DWORD session = 0;
    requireDisplay(ProcessIdToSessionId(GetCurrentProcessId(), &session) &&
                   session != 0 && session == WTSGetActiveConsoleSessionId() &&
                   GetSystemMetrics(SM_REMOTESESSION) == 0);
    const auto desktop = OpenInputDesktop(0, FALSE, DESKTOP_READOBJECTS);
    if (!desktop) throw DisplayChanged("input desktop inaccessible");
    bool allowed = false;
    try { allowed = objectNamed(desktop, L"Default"); }
    catch (...) { CloseDesktop(desktop); throw; }
    CloseDesktop(desktop);
    requireDisplay(allowed);
}

class PhysicalDpi final {
public:
    PhysicalDpi() {
        // No window or display device is opened before the authenticated RTC gate.
        SetProcessDpiAwarenessContext(DPI_AWARENESS_CONTEXT_PER_MONITOR_AWARE_V2);
        previous_ = SetThreadDpiAwarenessContext(DPI_AWARENESS_CONTEXT_PER_MONITOR_AWARE_V2);
        if (!previous_) throw CaptureError("per-monitor DPI awareness unavailable");
    }
    ~PhysicalDpi() { SetThreadDpiAwarenessContext(previous_); }
private:
    DPI_AWARENESS_CONTEXT previous_;
};

struct DisplayPath {
    LUID source, target;
    UINT32 sourceId, targetId, connector;
    std::wstring devicePath;
    std::array<std::uint64_t, 15> modeSignature;
    bool operator==(const DisplayPath &r) const {
        return sameLuid(source, r.source) && sameLuid(target, r.target) && sourceId == r.sourceId &&
               targetId == r.targetId && connector == r.connector && devicePath == r.devicePath &&
               modeSignature == r.modeSignature;
    }
};

DisplayPath physicalPath(const std::wstring &gdiName, const RECT &rect, SourceSize size) {
    // Active physical CCD path, not cloned/mirrored, indirect or an RDP target.
    UINT32 pathsCount = 0, modesCount = 0;
    requireDisplay(GetDisplayConfigBufferSizes(QDC_ONLY_ACTIVE_PATHS, &pathsCount, &modesCount) == ERROR_SUCCESS &&
                   pathsCount > 0 && pathsCount <= 64 && modesCount > 0 && modesCount <= 256);
    std::vector<DISPLAYCONFIG_PATH_INFO> paths(pathsCount);
    std::vector<DISPLAYCONFIG_MODE_INFO> modes(modesCount);
    requireDisplay(QueryDisplayConfig(QDC_ONLY_ACTIVE_PATHS, &pathsCount, paths.data(),
                                      &modesCount, modes.data(), nullptr) == ERROR_SUCCESS &&
                   pathsCount <= paths.size() && modesCount <= modes.size());
    std::optional<DisplayPath> match;
    for (UINT32 i = 0; i < pathsCount; ++i) {
        const auto &path = paths[i];
        const auto &s = path.sourceInfo;
        const auto &t = path.targetInfo;
        DISPLAYCONFIG_SOURCE_DEVICE_NAME src{};
        src.header = {DISPLAYCONFIG_DEVICE_INFO_GET_SOURCE_NAME, sizeof(src), s.adapterId, s.id};
        requireDisplay(DisplayConfigGetDeviceInfo(&src.header) == ERROR_SUCCESS);
        if (name(src.viewGdiDeviceName) != gdiName) continue;
        const auto connector = static_cast<UINT32>(t.outputTechnology);
        const bool physical = (connector <= DISPLAYCONFIG_OUTPUT_TECHNOLOGY_SDTVDONGLE && connector != 7) ||
                              connector == DISPLAYCONFIG_OUTPUT_TECHNOLOGY_DISPLAYPORT_USB_TUNNEL ||
                              connector == DISPLAYCONFIG_OUTPUT_TECHNOLOGY_INTERNAL;
        constexpr auto targetMask = DISPLAYCONFIG_TARGET_IN_USE | DISPLAYCONFIG_TARGET_FORCED_AVAILABILITY_BOOT |
            DISPLAYCONFIG_TARGET_FORCED_AVAILABILITY_PATH | DISPLAYCONFIG_TARGET_FORCED_AVAILABILITY_SYSTEM |
            DISPLAYCONFIG_TARGET_IS_HMD;
        requireDisplay(!match && physical && (path.flags & DISPLAYCONFIG_PATH_ACTIVE) &&
                       (s.statusFlags & DISPLAYCONFIG_SOURCE_IN_USE) && t.targetAvailable &&
                       (t.statusFlags & targetMask) == DISPLAYCONFIG_TARGET_IN_USE &&
                       t.rotation == DISPLAYCONFIG_ROTATION_IDENTITY && s.modeInfoIdx < modesCount &&
                       t.modeInfoIdx < modesCount);
        const auto &mode = modes[s.modeInfoIdx], &targetMode = modes[t.modeInfoIdx];
        requireDisplay(mode.infoType == DISPLAYCONFIG_MODE_INFO_TYPE_SOURCE && mode.id == s.id &&
                       sameLuid(mode.adapterId, s.adapterId) && mode.sourceMode.position.x == rect.left &&
                       mode.sourceMode.position.y == rect.top && mode.sourceMode.width == size.width &&
                       mode.sourceMode.height == size.height && targetMode.infoType == DISPLAYCONFIG_MODE_INFO_TYPE_TARGET &&
                       targetMode.id == t.id && sameLuid(targetMode.adapterId, t.adapterId));
        DISPLAYCONFIG_TARGET_DEVICE_NAME dest{};
        dest.header = {DISPLAYCONFIG_DEVICE_INFO_GET_TARGET_NAME, sizeof(dest), t.adapterId, t.id};
        requireDisplay(DisplayConfigGetDeviceInfo(&dest.header) == ERROR_SUCCESS &&
                       dest.outputTechnology == t.outputTechnology);
        // The target-name friendlyNameForced bit is not a forced-availability
        // bit; some ordinary physical outputs use a generic friendly name.
        const auto &signal = targetMode.targetMode.targetVideoSignalInfo;
        match = DisplayPath{s.adapterId, t.adapterId, s.id, t.id, connector, name(dest.monitorDevicePath),
            {static_cast<UINT32>(mode.sourceMode.pixelFormat), static_cast<UINT32>(t.scaling),
             t.refreshRate.Numerator, t.refreshRate.Denominator, static_cast<UINT32>(t.scanLineOrdering),
             signal.pixelRate, signal.hSyncFreq.Numerator, signal.hSyncFreq.Denominator,
             signal.vSyncFreq.Numerator, signal.vSyncFreq.Denominator, signal.activeSize.cx, signal.activeSize.cy,
             signal.totalSize.cx, signal.totalSize.cy, static_cast<UINT32>(signal.scanLineOrdering)}};
    }
    requireDisplay(match.has_value());
    return std::move(*match);
}

struct FrameLease {
    IDXGIOutputDuplication *owner;
    ~FrameLease() { if (owner) owner->ReleaseFrame(); }
    void release() {
        const auto out = owner;
        owner = nullptr;
        check(out->ReleaseFrame(), "Desktop Duplication release");
    }
};

struct TextureMap {
    ID3D11DeviceContext *context;
    ID3D11Texture2D *texture;
    D3D11_MAPPED_SUBRESOURCE data{};
    TextureMap(ID3D11DeviceContext *ctx, ID3D11Texture2D *tex) : context(ctx), texture(tex) {
        check(context->Map(texture, 0, D3D11_MAP_READ, 0, &data), "DXGI staging readback");
    }
    ~TextureMap() { context->Unmap(texture, 0); }
};
} // namespace

struct DesktopCapture::Impl {
    const PhysicalDpi dpi;
    const SourceSize size;
    const HMONITOR monitor;
    const std::wstring gdiName;
    const RECT rect;
    Nv12Scaler scaler;
    ComPtr<IDXGIFactory1> factory;
    ComPtr<IDXGIOutput1> output;
    ComPtr<ID3D11Device> device;
    ComPtr<ID3D11DeviceContext> context;
    ComPtr<IDXGIOutputDuplication> duplication;
    ComPtr<ID3D11Texture2D> staging;
    std::optional<DisplayPath> path;
    Clock::time_point recheckPath{};
    PointerShape pointer;
    bool separatePointer = false;
    LONGLONG lastPointer = 0;
    POINT pointerPosition{};
    std::vector<std::uint8_t> shapeBytes;
    std::vector<std::uint32_t> composited;

    Impl(const MonitorSpec &spec, VideoFormat format)
        : size(spec.size), monitor(reinterpret_cast<HMONITOR>(spec.handle)),
          gdiName(spec.device.begin(), spec.device.end()),
          rect{spec.x, spec.y, static_cast<LONG>(std::int64_t(spec.x) + size.width),
               static_cast<LONG>(std::int64_t(spec.y) + size.height)}, scaler(size, format) {
        requireDisplay(objectNamed(GetProcessWindowStation(), L"WinSta0") &&
                       objectNamed(GetThreadDesktop(GetCurrentThreadId()), L"Default"));
        requireInputDesktop();
        verifyMonitor();
        path = physicalPath(gdiName, rect, size);
        check(CreateDXGIFactory1(IID_PPV_ARGS(&factory)), "DXGI factory");
        ComPtr<IDXGIAdapter1> selectedAdapter;
        bool enumerationComplete = false;
        for (UINT a = 0; a < 64; ++a) {
            ComPtr<IDXGIAdapter1> adapter;
            const HRESULT ar = factory->EnumAdapters1(a, &adapter);
            if (ar == DXGI_ERROR_NOT_FOUND) { enumerationComplete = true; break; }
            check(ar, "DXGI enumerate adapter");
            bool outputsComplete = false;
            for (UINT o = 0; o < 64; ++o) {
                ComPtr<IDXGIOutput> item;
                const HRESULT orc = adapter->EnumOutputs(o, &item);
                if (orc == DXGI_ERROR_NOT_FOUND) { outputsComplete = true; break; }
                check(orc, "DXGI enumerate output");
                DXGI_OUTPUT_DESC desc{};
                check(item->GetDesc(&desc), "DXGI output identity");
                if (!desc.AttachedToDesktop) continue;
                RECT overlap{};
                if (desc.Monitor != monitor && name(desc.DeviceName) != gdiName &&
                    !IntersectRect(&overlap, &rect, &desc.DesktopCoordinates)) continue;
                requireDisplay(!output && exact(desc));
                check(item.As(&output), "DXGI output 1");
                selectedAdapter = adapter;
            }
            requireDisplay(outputsComplete);
        }
        requireDisplay(enumerationComplete && output && selectedAdapter);
        DXGI_ADAPTER_DESC1 adapterDesc{};
        check(selectedAdapter->GetDesc1(&adapterDesc), "DXGI selected adapter identity");
        requireDisplay(sameLuid(adapterDesc.AdapterLuid, path->source));
        verifyLive();
        check(D3D11CreateDevice(selectedAdapter.Get(), D3D_DRIVER_TYPE_UNKNOWN, nullptr,
                                D3D11_CREATE_DEVICE_BGRA_SUPPORT, nullptr, 0, D3D11_SDK_VERSION,
                                &device, nullptr, &context), "D3D11 selected adapter device");
        verifyLive();
        check(output->DuplicateOutput(device.Get(), &duplication), "DXGI DuplicateOutput");
        DXGI_OUTDUPL_DESC desc{};
        duplication->GetDesc(&desc);
        requireDisplay(desc.ModeDesc.Width == size.width && desc.ModeDesc.Height == size.height &&
                       desc.ModeDesc.Format == DXGI_FORMAT_B8G8R8A8_UNORM && desc.Rotation == DXGI_MODE_ROTATION_IDENTITY);
        D3D11_TEXTURE2D_DESC tex{};
        tex.Width = size.width; tex.Height = size.height;
        tex.MipLevels = 1; tex.ArraySize = 1;
        tex.Format = desc.ModeDesc.Format;
        tex.SampleDesc.Count = 1;
        tex.Usage = D3D11_USAGE_STAGING;
        tex.CPUAccessFlags = D3D11_CPU_ACCESS_READ;
        check(device->CreateTexture2D(&tex, nullptr, &staging), "DXGI staging texture");
        verifyLive();
    }

    bool exact(const DXGI_OUTPUT_DESC &desc) const {
        return desc.AttachedToDesktop && desc.Monitor == monitor && name(desc.DeviceName) == gdiName &&
               EqualRect(&desc.DesktopCoordinates, &rect) && desc.Rotation == DXGI_MODE_ROTATION_IDENTITY;
    }

    void verifyMonitor() const {
        MONITORINFOEXW info{};
        info.cbSize = sizeof(info);
        requireDisplay(AreDpiAwarenessContextsEqual(GetThreadDpiAwarenessContext(),
                                                   DPI_AWARENESS_CONTEXT_PER_MONITOR_AWARE_V2) &&
                       MonitorFromRect(&rect, MONITOR_DEFAULTTONULL) == monitor &&
                       GetMonitorInfoW(monitor, &info) && EqualRect(&info.rcMonitor, &rect) &&
                       name(info.szDevice) == gdiName);
    }

    void verifyLive() {
        requireInputDesktop();
        verifyMonitor();
        requireDisplay(factory->IsCurrent());
        DXGI_OUTPUT_DESC desc{};
        check(output->GetDesc(&desc), "DXGI live output identity");
        requireDisplay(exact(desc));
        const auto now = Clock::now();
        if (now >= recheckPath) {
            requireDisplay(path == physicalPath(gdiName, rect, size));
            recheckPath = now + 500ms;
        }
    }

    void updatePointer(const DXGI_OUTDUPL_FRAME_INFO &info) {
        if (info.LastMouseUpdateTime.QuadPart != 0 && info.LastMouseUpdateTime.QuadPart >= lastPointer) {
            lastPointer = info.LastMouseUpdateTime.QuadPart;
            separatePointer = info.PointerPosition.Visible != FALSE;
            pointerPosition = info.PointerPosition.Position; // output-relative top-left, not hotspot
        }
        if (!info.PointerShapeBufferSize) return;
        constexpr auto maxBytes = 8u * 1024 * 1024;
        auto capacity = info.PointerShapeBufferSize;
        for (unsigned attempt = 0; attempt < 2 && capacity > 0 && capacity <= maxBytes; ++attempt) {
            shapeBytes.resize(capacity);
            DXGI_OUTDUPL_POINTER_SHAPE_INFO shape{};
            UINT used = 0;
            const auto hr = duplication->GetFramePointerShape(capacity, shapeBytes.data(), &used, &shape);
            if (hr == DXGI_ERROR_MORE_DATA && used > capacity) { capacity = used; continue; }
            if (hr == DXGI_ERROR_ACCESS_LOST || hr == DXGI_ERROR_SESSION_DISCONNECTED) check(hr, "DXGI cursor shape");
            if (SUCCEEDED(hr) && used > 0 && used <= capacity) {
                pointer.set(static_cast<PointerKind>(shape.Type), shape.Width, shape.Height, shape.Pitch,
                            std::span<const std::uint8_t>(shapeBytes).first(used));
                return;
            }
            break;
        }
        pointer.clear(); // Unknown/malformed cursor is not drawn; never substitute another monitor's pointer.
    }

    bool grab(std::span<std::uint8_t> nv12) {
        verifyLive();
        DXGI_OUTDUPL_FRAME_INFO info{};
        ComPtr<IDXGIResource> resource;
        const auto hr = duplication->AcquireNextFrame(0, &info, &resource);
        if (hr == DXGI_ERROR_WAIT_TIMEOUT) return false;
        check(hr, "DXGI acquire frame");
        FrameLease lease{duplication.Get()};
        verifyLive();
        if (info.ProtectedContentMaskedOut) throw CaptureError("DXGI declined protected desktop content");
        updatePointer(info);
        ComPtr<ID3D11Texture2D> texture;
        if (!resource) throw CaptureError("DXGI missing frame texture");
        check(resource.As(&texture), "DXGI frame texture");
        D3D11_TEXTURE2D_DESC tex{};
        texture->GetDesc(&tex);
        requireDisplay(tex.Width == size.width && tex.Height == size.height && tex.MipLevels == 1 &&
                       tex.ArraySize == 1 && tex.Format == DXGI_FORMAT_B8G8R8A8_UNORM &&
                       tex.SampleDesc.Count == 1 && tex.SampleDesc.Quality == 0);
        context->CopyResource(staging.Get(), texture.Get());
        {
            const TextureMap map(context.Get(), staging.Get());
            const auto pitchBytes = map.data.RowPitch;
            if (!map.data.pData || pitchBytes < 4 * size.width || pitchBytes % 4 != 0)
                throw CaptureError("DXGI invalid BGRA staging row pitch");
            const auto pitch = std::size_t(pitchBytes) / 4;
            const auto *src = static_cast<const std::uint32_t *>(map.data.pData);
            if (separatePointer && pointer.valid()) {
                composited.resize(std::size_t(size.width) * size.height);
                for (unsigned y = 0; y < size.height; ++y)
                    std::memcpy(composited.data() + std::size_t(y) * size.width, src + y * pitch, 4 * size.width);
                pointer.blend(composited, size, pointerPosition.x, pointerPosition.y);
                scaler.convert(composited, size.width, nv12);
            } else {
                scaler.convert({src, pitch * (size.height - 1) + size.width}, pitch, nv12);
            }
        }
        lease.release();
        verifyLive();
        return true;
    }
};

DesktopCapture::DesktopCapture(const MonitorSpec &monitor, VideoFormat format)
    : impl_(std::make_unique<Impl>(monitor, format)) {}
DesktopCapture::~DesktopCapture() = default;
bool DesktopCapture::grab(std::span<std::uint8_t> nv12) { return impl_->grab(nv12); }
void DesktopCapture::verifyLive() { impl_->verifyLive(); }
std::uint64_t DesktopCapture::adapterLuid() const {
    const auto luid=impl_->path->source;
    return (std::uint64_t(static_cast<std::uint32_t>(luid.HighPart))<<32)|luid.LowPart;
}
SourceRefresh DesktopCapture::refreshRate() const {
    return {static_cast<unsigned>(impl_->path->modeSignature[2]),static_cast<unsigned>(impl_->path->modeSignature[3])};
}

} // namespace probe
