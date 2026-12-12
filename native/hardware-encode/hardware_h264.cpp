#include "hardware_h264.hpp"

#include <windows.h>
#include <codecapi.h>
#include <icodecapi.h>
#include <d3d11.h>
#include <d3d10.h>
#include <dxgi1_2.h>
#include <mfapi.h>
#include <mferror.h>
#include <mfidl.h>
#include <mftransform.h>
#include <wrl/client.h>

#include <algorithm>
#include <array>
#include <chrono>
#include <cstdio>
#include <cstring>
#include <deque>
#include <limits>
#include <atomic>
#include <mutex>


namespace hardware_encode {
namespace {
using Microsoft::WRL::ComPtr;
using Bytes = std::span<const std::uint8_t>;
constexpr std::int64_t timebase = 10000000;
constexpr std::size_t maxInFlight = 16;
constexpr DWORD maxEncodedBytes = 8 * 1024 * 1024;
void checked(HRESULT hr, const char* stage) { if (FAILED(hr)) throw Error(stage, hr); }
void require(bool condition, const char* stage) { if (!condition) throw Error(stage, E_INVALIDARG); }
std::uint64_t luidValue(LUID luid) {
    return (std::uint64_t(static_cast<std::uint32_t>(luid.HighPart)) << 32) | luid.LowPart;
}
std::wstring guidString(REFGUID guid) {
    wchar_t text[64]{};
    require(StringFromGUID2(guid, text, 64) != 0, "GUID format");
    return text;
}
struct Activations {
    IMFActivate** list = nullptr;
    UINT32 count = 0;
    Activations() {
        MFT_REGISTER_TYPE_INFO output{MFMediaType_Video, MFVideoFormat_H264};
        checked(MFTEnumEx(MFT_CATEGORY_VIDEO_ENCODER,
                         MFT_ENUM_FLAG_HARDWARE | MFT_ENUM_FLAG_SORTANDFILTER,
                         nullptr, &output, &list, &count), "MFTEnumEx hardware H264");
    }
    ~Activations() {
        for (UINT32 i = 0; i < count; ++i) list[i]->Release();
        CoTaskMemFree(list);
    }
};
std::wstring attributeString(IMFAttributes* attrs, REFGUID key) {
    wchar_t* text = nullptr;
    UINT32 length = 0;
    const auto hr = attrs->GetAllocatedString(key, &text, &length);
    std::wstring result;
    if (SUCCEEDED(hr) && text) result.assign(text, length);
    CoTaskMemFree(text);
    return result;
}
HardwareTransform transformInfo(IMFActivate* activation) {
    HardwareTransform info;
    info.name = attributeString(activation, MFT_FRIENDLY_NAME_Attribute);
    info.hardwareUrl = attributeString(activation, MFT_ENUM_HARDWARE_URL_Attribute);
    GUID clsid{};
    checked(activation->GetGUID(MFT_TRANSFORM_CLSID_Attribute, &clsid), "hardware MFT CLSID");
    info.clsid = guidString(clsid);
    UINT64 luid = 0;
    info.hasAdapterLuid = SUCCEEDED(activation->GetUINT64(MFT_ENUM_ADAPTER_LUID, &luid));
    info.adapterLuid = luid;
    require(!info.hardwareUrl.empty(), "hardware MFT has no hardware URL");
    return info;
}
void videoType(IMFMediaType* type, const GUID& subtype, const Config& c) {
    checked(type->SetGUID(MF_MT_MAJOR_TYPE, MFMediaType_Video), "video major type");
    checked(type->SetGUID(MF_MT_SUBTYPE, subtype), "video subtype");
    checked(MFSetAttributeSize(type, MF_MT_FRAME_SIZE, c.width, c.height), "video frame size");
    checked(MFSetAttributeRatio(type, MF_MT_FRAME_RATE, c.fps, 1), "video frame rate");
    checked(MFSetAttributeRatio(type, MF_MT_PIXEL_ASPECT_RATIO, 1, 1), "pixel aspect ratio");
    checked(type->SetUINT32(MF_MT_INTERLACE_MODE, MFVideoInterlace_Progressive), "progressive");
    checked(type->SetUINT32(MF_MT_VIDEO_PRIMARIES, MFVideoPrimaries_BT709), "BT709 primaries");
    checked(type->SetUINT32(MF_MT_TRANSFER_FUNCTION, MFVideoTransFunc_709), "BT709 transfer");
    checked(type->SetUINT32(MF_MT_YUV_MATRIX, MFVideoTransferMatrix_BT709), "BT709 YUV");
    checked(type->SetUINT32(MF_MT_VIDEO_NOMINAL_RANGE, MFNominalRange_16_235), "limited range");
}
void appendNal(std::vector<std::uint8_t>& out, Bytes nal) {
    constexpr std::array<std::uint8_t, 4> start{0, 0, 0, 1};
    out.insert(out.end(), start.begin(), start.end());
    out.insert(out.end(), nal.begin(), nal.end());
}
std::vector<Bytes> splitNals(Bytes bytes) {
    auto nals = annexBNals(bytes);
    if (!nals.empty()) return nals;
    while (!bytes.empty()) {
        if (bytes.size() < 4) return {};
        const std::size_t size = (std::size_t(bytes[0]) << 24) | (std::size_t(bytes[1]) << 16) |
                                 (std::size_t(bytes[2]) << 8) | bytes[3];
        bytes = bytes.subspan(4);
        if (!size || size > bytes.size()) return {};
        nals.push_back(bytes.first(size));
        bytes = bytes.subspan(size);
    }
    return nals;
}
// One outstanding BeginGetEvent at a time. This callback owns no encoder/transform,
// so late vendor callbacks cannot dereference the encoder after cancellation/destruction.
class EventSignal final : public IMFAsyncCallback {
    std::atomic<ULONG> refs_{1};
    std::mutex mutex_;
    ComPtr<IMFAsyncResult> result_;
    bool stopped_ = false;
public:
    HANDLE ready = nullptr;
    EventSignal() {
        ready = CreateEventW(nullptr, TRUE, FALSE, nullptr);
        if (!ready) throw Error("async wake event", HRESULT_FROM_WIN32(GetLastError()));
    }
    ~EventSignal() { CloseHandle(ready); }
    STDMETHODIMP QueryInterface(REFIID id, void** out) override {
        if (!out) return E_POINTER;
        *out = nullptr;
        if (id != __uuidof(IUnknown) && id != __uuidof(IMFAsyncCallback)) return E_NOINTERFACE;
        *out = static_cast<IMFAsyncCallback*>(this); AddRef(); return S_OK;
    }
    STDMETHODIMP_(ULONG) AddRef() override { return ++refs_; }
    STDMETHODIMP_(ULONG) Release() override {
        const auto remaining = --refs_;
        if (!remaining) delete this;
        return remaining;
    }
    STDMETHODIMP GetParameters(DWORD*, DWORD*) override { return E_NOTIMPL; }
    STDMETHODIMP Invoke(IMFAsyncResult* result) override {
        std::lock_guard<std::mutex> lock(mutex_);
        if (!stopped_) { result_ = result; SetEvent(ready); }
        return S_OK;
    }
    ComPtr<IMFAsyncResult> take() {
        std::lock_guard<std::mutex> lock(mutex_);
        ComPtr<IMFAsyncResult> result = std::move(result_);
        ResetEvent(ready);
        return result;
    }
    void stop() noexcept {
        std::lock_guard<std::mutex> lock(mutex_);
        stopped_ = true; result_.Reset(); SetEvent(ready);
    }
};
struct Bits {
    std::vector<std::uint8_t> rbsp;
    std::size_t offset = 0;
    explicit Bits(Bytes bytes) {
        unsigned zeros = 0;
        for (auto byte : bytes) {
            if (zeros >= 2 && byte == 3) { zeros = 0; continue; }
            rbsp.push_back(byte);
            zeros = byte == 0 ? zeros + 1 : 0;
        }
    }
    std::uint32_t bit() {
        require(offset < rbsp.size() * 8, "truncated H264 RBSP");
        const auto result = (rbsp[offset / 8] >> (7 - offset % 8)) & 1;
        ++offset;
        return result;
    }
    std::uint32_t ue() {
        unsigned zeros = 0;
        while (!bit()) require(++zeros <= 24, "H264 Exp-Golomb overflow");
        std::uint32_t value = 1;
        while (zeros--) value = (value << 1) | bit();
        return value - 1;
    }
};
} // namespace

Error::Error(const std::string& stage, std::int32_t result)
    : std::runtime_error([&] { char code[32]{}; std::snprintf(code, sizeof(code), " (0x%08X)",
        static_cast<unsigned>(result)); return stage + code; }()), result_(result) {}
Runtime::Runtime() {
    checked(CoInitializeEx(nullptr, COINIT_MULTITHREADED), "CoInitializeEx MTA");
    com_ = true;
    const auto hr = MFStartup(MF_VERSION);
    if (FAILED(hr)) { CoUninitialize(); com_ = false; throw Error("MFStartup", hr); }
    mf_ = true;
}
Runtime::~Runtime() { if (mf_) MFShutdown(); if (com_) CoUninitialize(); }
std::vector<HardwareTransform> enumerateHardwareH264() {
    Activations activations;
    std::vector<HardwareTransform> result;
    for (UINT32 i = 0; i < activations.count; ++i) result.push_back(transformInfo(activations.list[i]));
    return result;
}
std::vector<Adapter> enumerateAdapters() {
    ComPtr<IDXGIFactory1> factory;
    checked(CreateDXGIFactory1(IID_PPV_ARGS(&factory)), "DXGI factory");
    std::vector<Adapter> result;
    for (UINT i = 0; i < 64; ++i) {
        ComPtr<IDXGIAdapter1> adapter;
        const auto hr = factory->EnumAdapters1(i, &adapter);
        if (hr == DXGI_ERROR_NOT_FOUND) return result;
        checked(hr, "DXGI adapter enumeration");
        DXGI_ADAPTER_DESC1 desc{};
        checked(adapter->GetDesc1(&desc), "DXGI adapter description");
        result.push_back({desc.Description, luidValue(desc.AdapterLuid), desc.VendorId, desc.DeviceId, desc.Flags});
    }
    throw Error("too many DXGI adapters", E_UNEXPECTED);
}
void validateConfig(const Config& c) {
    require(!c.transformClsid.empty() && c.adapterLuid != 0, "explicit hardware CLSID and adapter LUID required");
    require(c.width >= 16 && c.width <= 1920 && c.height >= 16 && c.height <= 1080 &&
            !(c.width & 1) && !(c.height & 1), "unsupported even NV12 geometry");
    require(c.fps == 30 || c.fps == 60 || c.fps == 90 || c.fps == 144, "unsupported exact FPS");
    require(c.bitrate >= 500000 && c.bitrate <= 30000000, "unsupported exact bitrate");
    require(c.timeoutMs >= 1 && c.timeoutMs <= 30000, "invalid bounded timeout");
    std::uint64_t maxMbs = 0, maxFrame = 0, maxBps = 0;
    switch (c.level) {
    case 31: maxMbs = 108000; maxFrame = 3600; maxBps = 14000000; break;
    case 32: maxMbs = 216000; maxFrame = 5120; maxBps = 20000000; break;
    case 40: maxMbs = 245760; maxFrame = 8192; maxBps = 20000000; break;
    case 41: maxMbs = 245760; maxFrame = 8192; maxBps = 50000000; break;
    case 42: maxMbs = 522240; maxFrame = 8704; maxBps = 50000000; break;
    default: throw Error("unsupported negotiated baseline level", E_INVALIDARG);
    }
    const auto frame = std::uint64_t((c.width + 15) / 16) * ((c.height + 15) / 16);
    require(frame <= maxFrame && frame * c.fps <= maxMbs && c.bitrate <= maxBps,
            "combination exceeds negotiated H264 level (no silent FPS/bitrate clamp)");
}
std::vector<Bytes> annexBNals(Bytes bytes) {
    std::vector<Bytes> nals;
    std::size_t start = 0, zeros = 0;
    bool active = false;
    for (std::size_t i = 0; i < bytes.size(); ++i) {
        if (bytes[i] == 0) { ++zeros; continue; }
        if (bytes[i] == 1 && zeros >= 2) {
            if ((!active && i != zeros) || (active && i - zeros <= start)) return {};
            if (active) nals.push_back(bytes.subspan(start, i - zeros - start));
            start = i + 1;
            active = true;
        } else if (!active) return {};
        zeros = 0;
    }
    if (!active || bytes.size() - zeros <= start) return {};
    nals.push_back(bytes.subspan(start, bytes.size() - zeros - start));
    return nals;
}
Sps parseBaselineSps(Bytes nal) {
    require(nal.size() >= 5 && nal.size() <= 4096 && (nal[0] & 0x9f) == 7,
            "invalid SPS NAL");
    require(nal[1] == 66 && (nal[2] & 0x40) && !(nal[2] & 3), "SPS is not constrained baseline");
    Bits bits(nal.subspan(4));
    require(bits.ue() <= 31 && bits.ue() <= 12, "invalid baseline SPS IDs/frame number");
    const auto poc = bits.ue();
    if (poc == 0) require(bits.ue() <= 12, "invalid SPS POC size");
    else if (poc == 1) {
        bits.bit(); bits.ue(); bits.ue();
        const auto count = bits.ue();
        require(count <= 255, "invalid SPS POC cycle");
        for (unsigned i = 0; i < count; ++i) bits.ue();
    } else require(poc == 2, "invalid SPS POC type");
    require(bits.ue() <= 16, "invalid SPS reference count");
    bits.bit();
    const auto mw = bits.ue() + 1, mh = bits.ue() + 1;
    require(mw <= 256 && mh <= 256 && bits.bit() == 1, "SPS geometry/progressive mismatch");
    bits.bit();
    std::uint32_t left = 0, right = 0, top = 0, bottom = 0;
    if (bits.bit()) { left = bits.ue(); right = bits.ue(); top = bits.ue(); bottom = bits.ue(); }
    require(left == 0 && top == 0 && right * 2 < mw * 16 && bottom * 2 < mh * 16,
            "invalid SPS crop");
    return {nal[1], nal[2], nal[3], mw * 16 - right * 2, mh * 16 - bottom * 2};
}

struct HardwareH264::Impl {
    Config config;
    Evidence proof;
    ComPtr<IMFActivate> activation;
    ComPtr<IMFTransform> mft;
    ComPtr<IMFMediaEventGenerator> events;
    ComPtr<EventSignal> signal;
    ComPtr<ICodecAPI> codec;
    ComPtr<ID3D11Device> device;
    ComPtr<ID3D11DeviceContext> context;
    ComPtr<IMFDXGIDeviceManager> manager;
    struct Pending { std::int64_t pts; ComPtr<ID3D11Texture2D> texture; bool requestedIdr; };
    std::deque<Pending> pending;
    MFT_OUTPUT_STREAM_INFO outputInfo{};
    std::vector<std::uint8_t> sps, pps;
    HANDLE cancelEvent = nullptr;
    unsigned inputCredits = 0;
    bool haveOutput = false, drainComplete = false, drained = false;
    bool failed = false, hasInput = false;
    std::int64_t lastInput = -1, lastOutput = -1;
    DWORD inputId = 0, outputId = 0;

    explicit Impl(const Config& c) : config(c) {
        validateConfig(c);
        // Only these two exact geometries have completed sustained synthetic encode+decode.
        // Both1080p and smaller640x480 initialized but stalled/device-hung during testing.
        // Smaller/aligned is NOT sufficient proof of a safe driver path. Never retry those
        // paths based on initialization success or silently change the requested geometry.
        if (c.height != 720 || (c.width != 1280 && c.width != 1152))
            throw Error("hardware NV12 geometry not sustained-validated: only1280x720 or1152x720 enabled;1080p/480p disabled", E_NOTIMPL);
        cancelEvent = CreateEventW(nullptr, TRUE, FALSE, nullptr);
        if (!cancelEvent) throw Error("create cancel event", HRESULT_FROM_WIN32(GetLastError()));
        try { initialize(); } catch (...) { cleanup(); throw; }
    }
    ~Impl() { cleanup(); }
    void cleanup() noexcept {
        if (cancelEvent) SetEvent(cancelEvent);
        if (signal) signal->stop();
        if (mft) mft->ProcessMessage(MFT_MESSAGE_COMMAND_FLUSH, 0);
        if (activation) activation->ShutdownObject();
        events.Reset(); signal.Reset(); codec.Reset(); mft.Reset();
        activation.Reset(); pending.clear();
        manager.Reset(); context.Reset(); device.Reset();
        if (cancelEvent) { CloseHandle(cancelEvent); cancelEvent = nullptr; }
    }
    HRESULT control(REFGUID key, const char* name, ULONG value, bool boolean, bool required) {
        VARIANT v{}; v.vt = static_cast<VARTYPE>(boolean ? VT_BOOL : VT_UI4);
        if (boolean) v.boolVal = value ? VARIANT_TRUE : VARIANT_FALSE; else v.ulVal = value;
        const auto set = codec->SetValue(&key, &v);
        VARIANT actual{}; VariantInit(&actual);
        const auto get = codec->GetValue(&key, &actual);
        bool matches = false;
        if (SUCCEEDED(get)) {
            if (boolean && actual.vt == VT_BOOL) matches = (actual.boolVal != VARIANT_FALSE) == (value != 0);
            else if (actual.vt == VT_UI4) matches = actual.ulVal == value;
            else if (actual.vt == VT_I4) matches = static_cast<ULONG>(actual.lVal) == value;
        }
        char line[256]{};
        std::snprintf(line, sizeof(line), "%s request=%lu set=0x%08lX get=0x%08lX vt=%u value=%lu matched=%d",
                      name, value, set, get, actual.vt,
                      actual.vt == VT_BOOL ? ULONG(actual.boolVal != 0) : actual.ulVal, matches);
        if (proof.controls.size() < 64) proof.controls.emplace_back(line); // Diagnostic history is bounded.
        VariantClear(&actual);
        if (required) { checked(set, name); checked(get, name); require(matches, name); }
        return set;
    }
    void initialize() {
        Activations registered;
        for (UINT32 i = 0; i < registered.count; ++i) {
            auto info = transformInfo(registered.list[i]);
            if (_wcsicmp(info.clsid.c_str(), config.transformClsid.c_str()) != 0) continue;
            if (info.hasAdapterLuid && info.adapterLuid != config.adapterLuid) continue;
            proof.transform = std::move(info);
            activation = registered.list[i];
            break;
        }
        require(activation != nullptr, "selected registered hardware MFT unavailable for requested adapter");
        ComPtr<IDXGIFactory1> factory;
        checked(CreateDXGIFactory1(IID_PPV_ARGS(&factory)), "DXGI factory");
        ComPtr<IDXGIAdapter1> selected;
        for (UINT i = 0; i < 64; ++i) {
            ComPtr<IDXGIAdapter1> adapter;
            auto hr = factory->EnumAdapters1(i, &adapter);
            if (hr == DXGI_ERROR_NOT_FOUND) break;
            checked(hr, "DXGI adapters");
            DXGI_ADAPTER_DESC1 desc{};
            checked(adapter->GetDesc1(&desc), "DXGI description");
            if (luidValue(desc.AdapterLuid) == config.adapterLuid) {
                require(!(desc.Flags & DXGI_ADAPTER_FLAG_SOFTWARE), "software DXGI adapter rejected");
                proof.adapter = {desc.Description, config.adapterLuid, desc.VendorId, desc.DeviceId, desc.Flags};
                selected = adapter;
                break;
            }
        }
        require(selected != nullptr, "explicit adapter LUID not present");
        D3D_FEATURE_LEVEL level{};
        checked(D3D11CreateDevice(selected.Get(), D3D_DRIVER_TYPE_UNKNOWN, nullptr,
                                 D3D11_CREATE_DEVICE_VIDEO_SUPPORT, nullptr, 0, D3D11_SDK_VERSION,
                                 &device, &level, &context), "explicit-adapter D3D11 video device");
        ComPtr<IDXGIDevice> dxgiDevice;
        checked(device.As(&dxgiDevice), "device DXGI identity");
        ComPtr<IDXGIAdapter> boundAdapter;
        checked(dxgiDevice->GetAdapter(&boundAdapter), "bound device adapter");
        DXGI_ADAPTER_DESC boundDesc{};
        checked(boundAdapter->GetDesc(&boundDesc), "bound device description");
        require(luidValue(boundDesc.AdapterLuid) == config.adapterLuid, "bound device LUID mismatch");
        ComPtr<ID3D10Multithread> multithread;
        checked(device.As(&multithread), "D3D multithread interface");
        multithread->SetMultithreadProtected(TRUE);
        checked(activation->ActivateObject(IID_PPV_ARGS(&mft)), "activate selected hardware MFT");
        ComPtr<IMFAttributes> attrs;
        checked(mft->GetAttributes(&attrs), "hardware MFT attributes");
        UINT32 async = 0, aware = 0;
        attrs->GetUINT32(MF_TRANSFORM_ASYNC, &async);
        attrs->GetUINT32(MF_SA_D3D11_AWARE, &aware);
        proof.asynchronous = async != 0;
        proof.d3d11Aware = aware != 0;
        require(proof.d3d11Aware, "hardware MFT is not D3D11 aware; adapter binding unproved");
        if (proof.asynchronous) {
            checked(attrs->SetUINT32(MF_TRANSFORM_ASYNC_UNLOCK, TRUE), "unlock async MFT");
            checked(mft.As(&events), "async event generator");
        }
        UINT token = 0;
        checked(MFCreateDXGIDeviceManager(&token, &manager), "DXGI device manager");
        checked(manager->ResetDevice(device.Get(), token), "device manager reset explicit device");
        checked(mft->ProcessMessage(MFT_MESSAGE_SET_D3D_MANAGER,
                                   reinterpret_cast<ULONG_PTR>(manager.Get())), "bind D3D11 device manager");
        proof.deviceManagerBound = true;
        DWORD inputs = 0, outputs = 0;
        checked(mft->GetStreamCount(&inputs, &outputs), "MFT stream count");
        require(inputs == 1 && outputs == 1, "unsupported hardware stream topology");
        const auto ids = mft->GetStreamIDs(1, &inputId, 1, &outputId);
        if (ids != E_NOTIMPL) checked(ids, "MFT stream IDs");
        checked(mft.As(&codec), "hardware codec API");
        control(CODECAPI_AVLowLatencyMode, "AVLowLatencyMode", 1, true, true);
        control(CODECAPI_AVEncCommonRealTime, "AVEncCommonRealTime", 1, true, false);
        // Baseline syntax and every emitted slice additionally forbid B pictures. Some hardware
        // MFTs reject this optional property even though baseline output cannot contain B slices.
        control(CODECAPI_AVEncMPVDefaultBPictureCount, "BPictureCount (syntax enforced)", 0, false, false);
        control(CODECAPI_AVEncCommonRateControlMode, "RateControlMode CBR", eAVEncCommonRateControlMode_CBR, false, true);
        control(CODECAPI_AVEncCommonMeanBitRate, "MeanBitRate", config.bitrate, false, true);
        control(CODECAPI_AVEncMPVGOPSize, "GOPSize", config.fps, false, false);
        ComPtr<IMFMediaType> output;
        checked(MFCreateMediaType(&output), "output media type");
        videoType(output.Get(), MFVideoFormat_H264, config);
        checked(output->SetUINT32(MF_MT_AVG_BITRATE, config.bitrate), "output bitrate");
        checked(output->SetUINT32(MF_MT_MPEG2_PROFILE, eAVEncH264VProfile_Base), "baseline profile");
        checked(output->SetUINT32(MF_MT_MPEG2_LEVEL, config.level), "negotiated level");
        checked(mft->SetOutputType(outputId, output.Get(), 0), "set exact H264 output type");
        ComPtr<IMFMediaType> input;
        checked(MFCreateMediaType(&input), "input media type");
        videoType(input.Get(), MFVideoFormat_NV12, config);
        checked(input->SetUINT32(MF_MT_DEFAULT_STRIDE, config.width), "NV12 stride");
        checked(input->SetUINT32(MF_MT_SAMPLE_SIZE, config.width * config.height * 3 / 2), "NV12 size");
        checked(input->SetUINT32(MF_MT_FIXED_SIZE_SAMPLES, TRUE), "NV12 fixed samples");
        checked(mft->SetInputType(inputId, input.Get(), 0), "set exact NV12 input type");
        validateCurrent();
        checked(mft->GetOutputStreamInfo(outputId, &outputInfo), "output stream info");
        require(outputInfo.cbSize <= maxEncodedBytes, "oversized encoded output allocation");
        checked(mft->ProcessMessage(MFT_MESSAGE_NOTIFY_BEGIN_STREAMING, 0), "begin hardware streaming");
        checked(mft->ProcessMessage(MFT_MESSAGE_NOTIFY_START_OF_STREAM, 0), "start hardware stream");
        if (!proof.asynchronous) inputCredits = 1;
        else {
            signal.Attach(new EventSignal());
            checked(events->BeginGetEvent(signal.Get(), nullptr), "begin hardware async event");
        }
    }
    void validateCurrent() {
        for (bool output : {false, true}) {
            ComPtr<IMFMediaType> type;
            checked(output ? mft->GetOutputCurrentType(outputId, &type) : mft->GetInputCurrentType(inputId, &type),
                    "read current hardware type");
            GUID subtype{};
            checked(type->GetGUID(MF_MT_SUBTYPE, &subtype), "current subtype");
            require(subtype == (output ? MFVideoFormat_H264 : MFVideoFormat_NV12), "current subtype changed");
            UINT32 w = 0, h = 0, numerator = 0, denominator = 0;
            checked(MFGetAttributeSize(type.Get(), MF_MT_FRAME_SIZE, &w, &h), "current size");
            checked(MFGetAttributeRatio(type.Get(), MF_MT_FRAME_RATE, &numerator, &denominator), "current FPS");
            require(w == config.width && h == config.height && denominator &&
                    std::uint64_t(numerator) == std::uint64_t(config.fps) * denominator,
                    "hardware silently changed geometry/FPS");
            if (output) {
                UINT32 bitrate = 0, level = 0, profile = 0;
                checked(type->GetUINT32(MF_MT_AVG_BITRATE, &bitrate), "current bitrate");
                checked(type->GetUINT32(MF_MT_MPEG2_LEVEL, &level), "current level");
                checked(type->GetUINT32(MF_MT_MPEG2_PROFILE, &profile), "current profile");
                require(bitrate == config.bitrate && level == config.level &&
                        (profile == 66 || profile == eAVEncH264VProfile_ConstrainedBase),
                        "hardware silently changed bitrate/profile/level");
                proof.currentBitrate = bitrate; proof.currentFps = config.fps; proof.currentLevel = level;
                UINT32 blobSize = 0;
                if (SUCCEEDED(type->GetBlobSize(MF_MT_MPEG_SEQUENCE_HEADER, &blobSize)) && blobSize) {
                    require(blobSize <= 65536, "oversized sequence header");
                    std::vector<std::uint8_t> header(blobSize);
                    checked(type->GetBlob(MF_MT_MPEG_SEQUENCE_HEADER, header.data(), blobSize, nullptr), "sequence header");
                    for (auto nal : splitNals(header)) parameterSet(nal);
                }
            }
        }
        proof.currentTypesValidated = true;
    }
    void parameterSet(Bytes nal) {
        require(!nal.empty() && !(nal[0] & 0x80), "invalid encoded NAL header");
        if ((nal[0] & 31) == 7) {
            const auto actual = parseBaselineSps(nal);
            require(actual.width == config.width && actual.height == config.height && actual.level == config.level,
                    "emitted SPS geometry/level does not match negotiated current type");
            sps.assign(nal.begin(), nal.end()); proof.spsValidated = true;
        } else if ((nal[0] & 31) == 8) {
            require(nal.size() >= 2 && nal.size() <= 4096, "invalid PPS size");
            pps.assign(nal.begin(), nal.end());
        }
    }
    void alive(std::chrono::steady_clock::time_point deadline) {
        if (WaitForSingleObject(cancelEvent, 0) == WAIT_OBJECT_0) throw Error("hardware encoding cancelled", HRESULT_FROM_WIN32(ERROR_CANCELLED));
        if (std::chrono::steady_clock::now() >= deadline) throw Error("hardware async deadline exceeded", HRESULT_FROM_WIN32(WAIT_TIMEOUT));
        checked(device->GetDeviceRemovedReason(), "D3D11 device removal");
    }
    void wait(std::chrono::steady_clock::time_point deadline) {
        alive(deadline);
        const auto remaining = std::chrono::duration_cast<std::chrono::milliseconds>(deadline - std::chrono::steady_clock::now()).count();
        const DWORD timeout = static_cast<DWORD>(std::max<std::int64_t>(1, remaining));
        HANDLE handles[2]{cancelEvent, signal ? signal->ready : cancelEvent};
        const auto result = WaitForMultipleObjects(signal ? 2 : 1, handles, FALSE, timeout);
        if (result == WAIT_FAILED) throw Error("hardware event wait", HRESULT_FROM_WIN32(GetLastError()));
        alive(deadline);
    }
    bool event() {
        if (!proof.asynchronous) return false;
        auto completed = signal->take();
        if (!completed) return false;
        ComPtr<IMFMediaEvent> notification;
        checked(events->EndGetEvent(completed.Get(), &notification), "end hardware async event");
        checked(events->BeginGetEvent(signal.Get(), nullptr), "rearm hardware async event");
        HRESULT status = S_OK;
        checked(notification->GetStatus(&status), "hardware event status");
        checked(status, "hardware async event failure");
        MediaEventType type{};
        checked(notification->GetType(&type), "hardware event type");
        if (type == METransformNeedInput) {
            require(inputCredits < maxInFlight, "hardware input event credit bound");
            ++inputCredits;
        }
        else if (type == METransformHaveOutput) haveOutput = true;
        else if (type == METransformDrainComplete) drainComplete = true;
        else if (type == MEError) throw Error("hardware MEError event", E_FAIL);
        return true;
    }
    bool output(std::vector<EncodedUnit>& units) {
        ComPtr<IMFSample> allocated;
        if (!(outputInfo.dwFlags & MFT_OUTPUT_STREAM_PROVIDES_SAMPLES)) {
            ComPtr<IMFMediaBuffer> buffer;
            checked(MFCreateSample(&allocated), "output sample allocation");
            checked(MFCreateAlignedMemoryBuffer(std::max(outputInfo.cbSize, DWORD(1024 * 1024)),
                    outputInfo.cbAlignment ? outputInfo.cbAlignment - 1 : 0, &buffer), "output buffer allocation");
            checked(allocated->AddBuffer(buffer.Get()), "output sample buffer");
        }
        MFT_OUTPUT_DATA_BUFFER out{outputId, allocated.Get(), 0, nullptr};
        DWORD status = 0;
        const auto hr = mft->ProcessOutput(0, 1, &out, &status);
        ComPtr<IMFCollection> extra; extra.Attach(out.pEvents);
        ComPtr<IMFSample> sample;
        if (out.pSample == allocated.Get()) sample = std::move(allocated); else sample.Attach(out.pSample);
        if (hr == MF_E_TRANSFORM_NEED_MORE_INPUT) { haveOutput = false; return false; }
        if (hr == MF_E_TRANSFORM_STREAM_CHANGE) {
            validateCurrent();
            throw Error("unexpected hardware output stream change: rebuild required", hr);
        }
        checked(hr, "hardware ProcessOutput");
        require(sample != nullptr, "hardware produced no sample");
        LONGLONG pts = -1;
        checked(sample->GetSampleTime(&pts), "hardware output PTS");
        require(!pending.empty() && pts == pending.front().pts && pts > lastOutput,
                "hardware reordered/dropped/changed monotonic input PTS");
        ComPtr<IMFMediaBuffer> buffer;
        checked(sample->ConvertToContiguousBuffer(&buffer), "encoded buffer");
        BYTE* raw = nullptr; DWORD length = 0;
        checked(buffer->Lock(&raw, nullptr, &length), "encoded buffer lock");
        std::vector<std::uint8_t> copy;
        try {
            require(length && length <= maxEncodedBytes, "invalid encoded AU size");
            copy.assign(raw, raw + length);
        } catch (...) { buffer->Unlock(); throw; }
        checked(buffer->Unlock(), "encoded buffer unlock");
        auto nals = splitNals(copy);
        require(!nals.empty(), "hardware output is neither Annex B nor 4-byte AVCC");
        bool idr = false, picture = false;
        for (auto nal : nals) {
            parameterSet(nal);
            const auto type = nal[0] & 31;
            if (type == 5 || type == 1) {
                picture = true; idr = idr || type == 5;
                Bits slice(nal.subspan(1)); slice.ue(); const auto kind = slice.ue();
                require(kind <= 9 && (kind % 5 == 0 || kind % 5 == 2), "B/SP/SI slice rejected in low-latency baseline output");
            }
        }
        require(picture && proof.spsValidated && !pps.empty(), "missing picture or validated SPS/PPS");
        require(!pending.front().requestedIdr || idr, "hardware failed requested IDR");
        EncodedUnit unit{{}, pts, idr};
        if (idr) { appendNal(unit.annexB, sps); appendNal(unit.annexB, pps); }
        for (auto nal : nals) if ((nal[0] & 31) != 7 && (nal[0] & 31) != 8) appendNal(unit.annexB, nal);
        units.push_back(std::move(unit));
        lastOutput = pts; pending.pop_front();
        haveOutput = false;
        return true;
    }
    void pump(std::vector<EncodedUnit>& units) {
        for (unsigned i = 0; i < 128; ++i) {
            if (proof.asynchronous) {
                if (!event()) return;
                if (haveOutput) output(units);
            } else if (!output(units)) return;
        }
        throw Error("hardware event/output storm limit", E_UNEXPECTED);
    }
    std::vector<EncodedUnit> encode(Bytes nv12, std::int64_t pts, bool force) {
        require(!drained && !failed, "encoder is drained/failed");
        require(nv12.size() == std::size_t(config.width) * config.height * 3 / 2, "exact packed NV12 input required");
        require(pts >= 0 && pts > lastInput && pts <= std::numeric_limits<std::int64_t>::max() - timebase,
                "strictly increasing nonnegative media PTS required");
        const auto deadline = std::chrono::steady_clock::now() + std::chrono::milliseconds(config.timeoutMs);
        std::vector<EncodedUnit> result;
        for (;;) {
            alive(deadline); pump(result);
            if (inputCredits && pending.size() < maxInFlight) break;
            wait(deadline);
        }
        if (force) checked(control(CODECAPI_AVEncVideoForceKeyFrame, "ForceKeyFrame", 1, false, false), "force hardware keyframe");
        D3D11_TEXTURE2D_DESC desc{};
        desc.Width = config.width; desc.Height = config.height;
        desc.MipLevels = 1; desc.ArraySize = 1;
        desc.Format = DXGI_FORMAT_NV12; desc.SampleDesc.Count = 1;
        desc.Usage = D3D11_USAGE_DEFAULT;
        ComPtr<ID3D11Texture2D> texture;
        D3D11_SUBRESOURCE_DATA pixels{nv12.data(), config.width, config.width * config.height * 3 / 2};
        checked(device->CreateTexture2D(&desc, &pixels, &texture), "NV12 texture on explicit device");
        ComPtr<ID3D11Device> textureDevice;
        texture->GetDevice(&textureDevice);
        require(textureDevice.Get() == device.Get(), "NV12 texture device identity changed");
        ComPtr<IMFMediaBuffer> buffer;
        checked(MFCreateDXGISurfaceBuffer(__uuidof(ID3D11Texture2D), texture.Get(), 0, FALSE, &buffer), "NV12 DXGI surface buffer");
        checked(buffer->SetCurrentLength(config.width * config.height * 3 / 2), "NV12 surface length");
        ComPtr<IMFSample> sample;
        checked(MFCreateSample(&sample), "input sample allocation");
        checked(sample->AddBuffer(buffer.Get()), "input DXGI surface");
        checked(sample->SetSampleTime(pts), "input original PTS");
        checked(sample->SetSampleDuration(timebase / config.fps), "input sample duration");
        checked(mft->ProcessInput(inputId, sample.Get(), 0), "hardware NV12 ProcessInput");
        pending.push_back({pts, texture, force}); lastInput = pts; hasInput = true;
        if (proof.asynchronous) --inputCredits;
        pump(result);
        return result;
    }
    std::vector<EncodedUnit> pollOutput(std::uint32_t timeoutMs) {
        require(!drained && !failed && timeoutMs <= 250, "invalid non-draining output poll");
        const auto deadline = std::chrono::steady_clock::now() + std::chrono::milliseconds(timeoutMs);
        std::vector<EncodedUnit> result;
        for (;;) {
            if (WaitForSingleObject(cancelEvent, 0) == WAIT_OBJECT_0)
                throw Error("hardware encoding cancelled", HRESULT_FROM_WIN32(ERROR_CANCELLED));
            checked(device->GetDeviceRemovedReason(), "D3D11 device removal");
            pump(result);
            if (!result.empty() || std::chrono::steady_clock::now() >= deadline) return result;
            const auto remaining = std::chrono::duration_cast<std::chrono::milliseconds>(deadline - std::chrono::steady_clock::now()).count();
            HANDLE handles[2]{cancelEvent, signal ? signal->ready : cancelEvent};
            const auto status = WaitForMultipleObjects(signal ? 2 : 1, handles, FALSE,
                static_cast<DWORD>(std::max<std::int64_t>(1, remaining)));
            if (status == WAIT_FAILED) throw Error("hardware output poll wait", HRESULT_FROM_WIN32(GetLastError()));
        }
    }
    std::vector<EncodedUnit> drain() {
        require(!drained && !failed, "encoder already drained/failed");
        const auto deadline = std::chrono::steady_clock::now() + std::chrono::milliseconds(config.timeoutMs);
        checked(mft->ProcessMessage(MFT_MESSAGE_NOTIFY_END_OF_STREAM, inputId), "end hardware input");
        checked(mft->ProcessMessage(MFT_MESSAGE_COMMAND_DRAIN, 0), "drain hardware MFT");
        std::vector<EncodedUnit> result;
        for (;;) {
            alive(deadline); pump(result);
            if (proof.asynchronous ? drainComplete : pending.empty()) break;
            wait(deadline);
        }
        require(pending.empty(), "hardware drain lost pending frames");
        require(!hasInput || proof.spsValidated, "initialize-only is not encoded output support");
        drained = true;
        return result;
    }
};
HardwareH264::HardwareH264(const Config& config) : impl_(std::make_unique<Impl>(config)) {}
HardwareH264::~HardwareH264() = default;
std::vector<EncodedUnit> HardwareH264::encodeNv12(Bytes nv12, std::int64_t pts, bool idr) {
    try { return impl_->encode(nv12, pts, idr); } catch (...) { impl_->failed = true; throw; }
}
std::vector<EncodedUnit> HardwareH264::pollOutput(std::uint32_t timeoutMs) {
    try { return impl_->pollOutput(timeoutMs); } catch (...) { impl_->failed = true; throw; }
}
std::vector<EncodedUnit> HardwareH264::drain() {
    try { return impl_->drain(); } catch (...) { impl_->failed = true; throw; }
}
void HardwareH264::cancel() noexcept { if (impl_ && impl_->cancelEvent) SetEvent(impl_->cancelEvent); }
const Evidence& HardwareH264::evidence() const noexcept { return impl_->proof; }
} // namespace hardware_encode
