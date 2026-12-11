#include "h264_encoder.hpp"

#include <windows.h>
#include <codecapi.h>
#include <mfapi.h>
#include <mferror.h>
#include <mfidl.h>
#include <mftransform.h>
#include <wmcodecdsp.h>
#include <wrl/client.h>

#include <algorithm>
#include <array>
#include <cstdio>
#include <cstring>
#include <deque>
#include <chrono>

namespace probe {
namespace {
using Microsoft::WRL::ComPtr;
using Bytes = std::span<const std::uint8_t>;
using Nals = std::vector<Bytes>;

constexpr DWORD kMaxBuffer = 4 * 1024 * 1024;
constexpr std::array<std::uint8_t, 4> kStart{0, 0, 0, 1};

void check(HRESULT hr, const char *operation) {
    if (SUCCEEDED(hr)) return;
    char message[128]{};
    std::snprintf(message, sizeof(message), "%s (0x%08lX)", operation,
                  static_cast<unsigned long>(hr));
    throw EncoderError(message);
}

struct BufferLock {
    IMFMediaBuffer &buffer;
    BYTE *data = nullptr;
    DWORD length = 0;
    bool locked = false;

    explicit BufferLock(IMFMediaBuffer &source) : buffer(source) {
        check(buffer.Lock(&data, nullptr, &length), "MF buffer lock");
        locked = true;
    }
    ~BufferLock() { if (locked) buffer.Unlock(); }
    void unlock() {
        locked = false;
        check(buffer.Unlock(), "MF buffer unlock");
    }
};

struct Yuv { std::uint8_t y, u, v; };

// All paint operations use even coordinates for 4:2:0. No device or capture APIs.
void rect(std::uint8_t *nv12, unsigned x, unsigned y, unsigned w, unsigned h, Yuv color) {
    for (unsigned row = y; row < y + h; ++row)
        std::memset(nv12 + row * kWidth + x, color.y, w);
    auto *uv = nv12 + kWidth * kHeight;
    for (unsigned row = y / 2; row < (y + h) / 2; ++row)
        for (unsigned col = x; col < x + w; col += 2) {
            uv[row * kWidth + col] = color.u;
            uv[row * kWidth + col + 1] = color.v;
        }
}

void paintNv12(std::uint8_t *bytes, std::uint32_t index) {
    std::memset(bytes + kWidth * kHeight, 128, kWidth * kHeight / 2);
    for (unsigned y = 0; y < kHeight; ++y)
        for (unsigned x = 0; x < kWidth; ++x)
            bytes[y * kWidth + x] = static_cast<std::uint8_t>(27 + x / 32 + y / 48 +
                ((x % 40 < 2 || y % 40 < 2) ? 13 : 0));

    constexpr std::array<std::array<unsigned, 7>, 9> label{{ // SYNTHETIC, 5x7
        {15, 16, 16, 14, 1, 1, 30}, {17, 17, 10, 4, 4, 4, 4},
        {17, 25, 21, 19, 17, 17, 17}, {31, 4, 4, 4, 4, 4, 4},
        {17, 17, 17, 31, 17, 17, 17}, {31, 16, 16, 30, 16, 16, 31},
        {31, 4, 4, 4, 4, 4, 4}, {31, 4, 4, 4, 4, 4, 31},
        {15, 16, 16, 16, 16, 16, 15},
    }};
    for (unsigned glyph = 0; glyph < label.size(); ++glyph)
        for (unsigned y = 0; y < 7; ++y)
            for (unsigned x = 0; x < 5; ++x)
                if ((label[glyph][y] & (16u >> x)) != 0)
                    rect(bytes, 24 + glyph * 24 + x * 4, 20 + y * 4, 4, 4, {218, 128, 128});

    const auto bounce = [](unsigned value, unsigned extent) {
        const unsigned phase = value % (2 * extent);
        return phase <= extent ? phase : 2 * extent - phase;
    };
    const unsigned left = 24 + bounce(index * 6, 404);
    const unsigned top = 64 + bounce(index * 4, 148);
    rect(bytes, left + 6, top + 8, 188, 106, {19, 128, 128});
    rect(bytes, left, top, 188, 106, {226, 128, 128});
    rect(bytes, left + 4, top + 4, 180, 98, {96, 191, 82});
    rect(bytes, left + 12, top + 12, 164, 20, {169, 161, 56});
    rect(bytes, left + 12, top + 40, 54, 52, {204, 83, 149});
    rect(bytes, left + 76, top + 42, 96, 8, {220, 127, 128});
    rect(bytes, left + 76, top + 58, 74, 8, {188, 141, 107});
    rect(bytes, left + 76, top + 74, 56, 8, {165, 155, 90});
    rect(bytes, 24, 334, 592, 4, {66, 128, 128});
    rect(bytes, 24 + ((index * 8) % 560), 332, 32, 8, {222, 101, 142});
}

void appendNal(std::vector<std::uint8_t> &annexB, Bytes nal) {
    annexB.insert(annexB.end(), kStart.begin(), kStart.end());
    annexB.insert(annexB.end(), nal.begin(), nal.end());
}

Nals lengthNals(Bytes bytes, unsigned prefix) {
    Nals result;
    while (!bytes.empty()) {
        if (bytes.size() < prefix) return {};
        std::size_t length = 0;
        for (unsigned i = 0; i < prefix; ++i) length = (length << 8) | bytes[i];
        bytes = bytes.subspan(prefix);
        if (length == 0 || length > bytes.size()) return {};
        result.push_back(bytes.first(length));
        bytes = bytes.subspan(length);
    }
    return result;
}

void mediaType(IMFMediaType &media, const GUID &subtype, const VideoFormat &format) {
    check(media.SetGUID(MF_MT_MAJOR_TYPE, MFMediaType_Video), "MF video major type");
    check(media.SetGUID(MF_MT_SUBTYPE, subtype), "MF video subtype");
    check(MFSetAttributeSize(&media, MF_MT_FRAME_SIZE, format.width, format.height), "MF frame size");
    check(MFSetAttributeRatio(&media, MF_MT_FRAME_RATE, format.fps, 1), "MF frame rate");
    check(MFSetAttributeRatio(&media, MF_MT_PIXEL_ASPECT_RATIO, 1, 1), "MF pixel aspect");
    check(media.SetUINT32(MF_MT_INTERLACE_MODE, MFVideoInterlace_Progressive), "MF progressive scan");
    if (format != kSyntheticFormat) {
        check(media.SetUINT32(MF_MT_VIDEO_PRIMARIES, MFVideoPrimaries_BT709), "MF BT.709 primaries");
        check(media.SetUINT32(MF_MT_TRANSFER_FUNCTION, MFVideoTransFunc_709), "MF BT.709 transfer");
        check(media.SetUINT32(MF_MT_YUV_MATRIX, MFVideoTransferMatrix_BT709), "MF BT.709 matrix");
        check(media.SetUINT32(MF_MT_VIDEO_NOMINAL_RANGE, MFNominalRange_16_235), "MF video range");
    }
}

HRESULT setUInt32(ICodecAPI &codec, const GUID &key, ULONG value) {
    VARIANT v{};
    v.vt = VT_UI4;
    v.ulVal = value;
    return codec.SetValue(&key, &v);
}
} // namespace

std::vector<std::span<const std::uint8_t>> annexBNals(Bytes bytes) {
    // Treat all zeros preceding 00 00 01 as Annex B separators/trailing zeros.
    // Emulation prevention in a valid NAL prevents 00 00 01 inside its payload.
    Nals result;
    std::size_t start = 0;
    std::size_t zeros = 0;
    bool inNal = false;
    for (std::size_t i = 0; i < bytes.size(); ++i) {
        if (bytes[i] == 0) {
            ++zeros;
            continue;
        }
        if (bytes[i] == 1 && zeros >= 2) {
            if (!inNal && i != zeros) return {};
            if (inNal) {
                if (i - zeros <= start) return {};
                result.push_back(bytes.subspan(start, i - zeros - start));
            }
            start = i + 1;
            inNal = true;
        } else if (!inNal) {
            return {};
        }
        zeros = 0;
    }
    if (!inNal || bytes.size() - zeros <= start) return {};
    result.push_back(bytes.subspan(start, bytes.size() - zeros - start));
    return result;
}

std::optional<SourceSize> avcSpsSize(Bytes sps) {
    if (sps.size() < 5 || sps.size() > 4096 || (sps[0] & 31) != 7 || sps[1] != 0x42) return {};
    std::vector<std::uint8_t> rbsp;
    unsigned zeros = 0;
    for (const auto b : sps.subspan(4)) {
        if (zeros >= 2 && b == 3) { zeros = 0; continue; }
        rbsp.push_back(b);
        zeros = b == 0 ? zeros + 1 : 0;
    }
    std::size_t offset = 0;
    bool valid = true;
    const auto bit = [&]() -> unsigned {
        if (offset >= rbsp.size() * 8) { valid = false; return 1; }
        const auto value = (rbsp[offset / 8] >> (7 - (offset % 8))) & 1u;
        ++offset;
        return value;
    };
    const auto ue = [&]() {
        unsigned count = 0;
        while (!bit()) if (++count > 24) { valid = false; return 0u; }
        unsigned value = 1;
        while (count--) value = (value << 1) | bit();
        return value - 1;
    };
    if (ue() > 31 || ue() > 12) return {}; // SPS ID, log2_max_frame_num_minus4
    const auto poc = ue();
    if (poc == 0) { if (ue() > 12) return {}; }
    else if (poc == 1) {
        bit(); ue(); ue(); // skip zero-delta flag and two signed offsets (same codeword extent)
        const auto count = ue();
        if (count > 255) return {};
        for (unsigned i = 0; i < count; ++i) ue();
    } else if (poc != 2) return {};
    ue(); bit(); // reference frames and gaps flag
    const auto width = (ue() + 1) * 16, height = (ue() + 1) * 16;
    if (!bit()) return {}; // frame_mbs_only_flag
    bit(); // direct_8x8_inference_flag
    if (!bit()) return valid ? std::optional<SourceSize>{{width, height}} : std::nullopt;
    const auto left = ue(), right = ue(), top = ue(), bottom = ue();
    if (!valid || left != 0 || top != 0 || 2 * right >= width || 2 * bottom >= height) return {};
    return SourceSize{width - 2 * right, height - 2 * bottom};
}

MfRuntime::MfRuntime() {
    check(CoInitializeEx(nullptr, COINIT_MULTITHREADED), "COM initialization");
    const HRESULT hr = MFStartup(MF_VERSION, MFSTARTUP_NOSOCKET);
    if (FAILED(hr)) CoUninitialize();
    check(hr, "Media Foundation startup");
}

MfRuntime::~MfRuntime() {
    MFShutdown();
    CoUninitialize();
}

struct H264Encoder::Impl {
    ComPtr<IMFTransform> mft;
    ComPtr<ICodecAPI> codec;
    DWORD input = 0, output = 0;
    MFT_OUTPUT_STREAM_INFO outputInfo{};
    std::vector<std::uint8_t> sps, pps;
    unsigned lengthPrefix = 4;
    const VideoFormat format;
    const unsigned level;
    const bool legacy;
    bool gotIdr = false;
    struct Input { std::uint32_t index; std::int64_t pts; };
    std::deque<Input> pending; // at most 16 inputs; exact accepted PTS, not emitted count
    std::int64_t lastInput = -1;

    Impl(VideoFormat requested, unsigned requestedLevel)
        : format(requested), level(requestedLevel), legacy(format == kSyntheticFormat) {
        if (format.width < 2 || format.width > 1920 || format.height < 2 || format.height > 1080 ||
            ((format.width | format.height) & 1) || !fitsLevel(format, level) ||
            (legacy ? level > kMaxH264Level : level > kMaxDesktopH264Level ||
             !validDesktopPreset({format.fps, format.bitrate})))
            throw EncoderError("Unsupported H264 output format or level");
        // Pin the Microsoft software MFT, rather than enumerating or opening hardware.
        check(CoCreateInstance(__uuidof(CMSH264EncoderMFT), nullptr, CLSCTX_INPROC_SERVER,
                               IID_PPV_ARGS(&mft)), "Microsoft H264 encoder activation");
        ComPtr<IMFAttributes> attrs;
        if (SUCCEEDED(mft->GetAttributes(&attrs))) {
            if (MFGetAttributeUINT32(attrs.Get(), MF_TRANSFORM_ASYNC, FALSE))
                throw EncoderError("Unexpected asynchronous H264 encoder");
            check(attrs->SetUINT32(MF_LOW_LATENCY, TRUE), "MF low latency attribute");
        }
        check(mft.As(&codec), "H264 ICodecAPI");
        VARIANT lowLatency{};
        lowLatency.vt = VT_BOOL;
        lowLatency.boolVal = VARIANT_TRUE;
        check(codec->SetValue(&CODECAPI_AVLowLatencyMode, &lowLatency), "MF low latency mode");
        // Baseline does not permit B slices. Verify the actual SPS and output order.
        check(setUInt32(*codec.Get(), CODECAPI_AVEncMPVDefaultBPictureCount, 0), "MF no B pictures");
        setUInt32(*codec.Get(), CODECAPI_AVEncMPVGOPSize, format.fps);
        if (!legacy) {
            // MF_MT_AVG_BITRATE is the required target on the output type. Ask the
            // software MFT to use low-latency CBR where the property is supported.
            check(setUInt32(*codec.Get(), CODECAPI_AVEncCommonRateControlMode, eAVEncCommonRateControlMode_CBR), "MF CBR mode");
        }

        DWORD inputs = 0, outputs = 0;
        check(mft->GetStreamCount(&inputs, &outputs), "H264 stream count");
        if (inputs != 1 || outputs != 1) throw EncoderError("Unexpected H264 stream count");
        const HRESULT ids = mft->GetStreamIDs(1, &input, 1, &output);
        if (ids != E_NOTIMPL) check(ids, "H264 stream ids");

        ComPtr<IMFMediaType> out;
        check(MFCreateMediaType(&out), "H264 media type allocation");
        mediaType(*out.Get(), MFVideoFormat_H264, format);
        check(out->SetUINT32(MF_MT_AVG_BITRATE, format.bitrate), "H264 bitrate");
        check(out->SetUINT32(MF_MT_MPEG2_LEVEL, level), "H264 level");
        check(out->SetUINT32(MF_MT_MPEG2_PROFILE, eAVEncH264VProfile_ConstrainedBase), "H264 profile");
        HRESULT outputType = mft->SetOutputType(output, out.Get(), 0);
        if (outputType == MF_E_INVALIDMEDIATYPE || outputType == E_INVALIDARG) {
            // Some Windows versions expose only Base here, but emit a constrained-baseline SPS.
            // Never accept this fallback unless the emitted constraint bits are verified below.
            check(out->SetUINT32(MF_MT_MPEG2_PROFILE, eAVEncH264VProfile_Base), "H264 baseline profile");
            outputType = mft->SetOutputType(output, out.Get(), 0);
        }
        check(outputType, "H264 output type");

        ComPtr<IMFMediaType> in;
        check(MFCreateMediaType(&in), "NV12 media type allocation");
        mediaType(*in.Get(), MFVideoFormat_NV12, format);
        check(in->SetUINT32(MF_MT_DEFAULT_STRIDE, format.width), "NV12 stride");
        check(in->SetUINT32(MF_MT_SAMPLE_SIZE, static_cast<DWORD>(format.nv12Bytes())), "NV12 sample size");
        check(mft->SetInputType(input, in.Get(), 0), "NV12 input type");
        if (!legacy) {
            check(setUInt32(*codec.Get(), CODECAPI_AVEncCommonMeanBitRate, format.bitrate), "MF mean bitrate");
            const auto verifyProperty = [&](const GUID &key, ULONG expected) {
                VARIANT value{};
                check(codec->GetValue(&key, &value), "MF codec property readback");
                const bool equal = value.vt == VT_UI4 && value.ulVal == expected;
                VariantClear(&value);
                if (!equal) throw EncoderError("MF codec property differs from request");
            };
            verifyProperty(CODECAPI_AVEncCommonRateControlMode, eAVEncCommonRateControlMode_CBR);
            verifyProperty(CODECAPI_AVEncCommonMeanBitRate, format.bitrate);
            ComPtr<IMFMediaType> current;
            UINT32 bitrate = 0, w = 0, h = 0, fps = 0, scale = 0;
            check(mft->GetOutputCurrentType(output, &current), "H264 configured output type");
            check(current->GetUINT32(MF_MT_AVG_BITRATE, &bitrate), "H264 configured target bitrate");
            check(MFGetAttributeSize(current.Get(), MF_MT_FRAME_SIZE, &w, &h), "H264 configured picture size");
            check(MFGetAttributeRatio(current.Get(), MF_MT_FRAME_RATE, &fps, &scale), "H264 configured frame rate");
            if (bitrate != format.bitrate || w != format.width || h != format.height || !scale ||
                fps != std::uint64_t(scale) * format.fps)
                throw EncoderError("H264 encoder output type differs from the requested format");
        }
        setUInt32(*codec.Get(), CODECAPI_AVEncMPVGOPSize, format.fps);
        check(mft->GetOutputStreamInfo(output, &outputInfo), "H264 output stream info");
        check(mft->ProcessMessage(MFT_MESSAGE_NOTIFY_BEGIN_STREAMING, 0), "H264 begin streaming");
        check(mft->ProcessMessage(MFT_MESSAGE_NOTIFY_START_OF_STREAM, 0), "H264 start stream");
        refreshHeader();
    }

    void remember(Bytes nal) {
        switch (nal[0] & 31) {
        case 7: {
            if (nal.size() < 4 || nal[1] != 0x42 || (nal[2] & 0x4f) != 0x40 || nal[3] > level ||
                (!legacy && !fitsLevel(format, nal[3])))
                throw EncoderError("H264 SPS is not the negotiated constrained baseline level");
            if (!legacy) {
                const auto size = avcSpsSize(nal);
                if (!size || size->width != format.width || size->height != format.height)
                    throw EncoderError("H264 SPS does not match the negotiated picture size");
            }
            sps.assign(nal.begin(), nal.end());
            break;
        }
        case 8:
            pps.assign(nal.begin(), nal.end());
            break;
        }
    }

    void refreshHeader() {
        ComPtr<IMFMediaType> current;
        if (FAILED(mft->GetOutputCurrentType(output, &current))) return;
        UINT32 length = 0;
        if (FAILED(current->GetBlobSize(MF_MT_MPEG_SEQUENCE_HEADER, &length)) || length == 0) return;
        if (length > 65536) throw EncoderError("Unexpected H264 sequence header size");
        std::vector<std::uint8_t> bytes(length);
        check(current->GetBlob(MF_MT_MPEG_SEQUENCE_HEADER, bytes.data(), length, nullptr),
              "H264 sequence header");
        auto nals = annexBNals(bytes);
        if (!nals.empty()) {
            for (auto n : nals) remember(n);
            return;
        }
        // AVCDecoderConfigurationRecord is also accepted when supplied as a sequence header.
        if (bytes.size() < 7 || bytes[0] != 1) return;
        lengthPrefix = (bytes[4] & 3) + 1u;
        Bytes tail = Bytes(bytes).subspan(6);
        const auto readParameters = [&](unsigned count) {
            while (count-- != 0) {
                if (tail.size() < 2) throw EncoderError("Truncated AVC configuration");
                const unsigned size = (static_cast<unsigned>(tail[0]) << 8) | tail[1];
                tail = tail.subspan(2);
                if (size == 0 || size > tail.size()) throw EncoderError("Invalid AVC configuration");
                remember(tail.first(size));
                tail = tail.subspan(size);
            }
        };
        readParameters(bytes[5] & 31);
        if (tail.empty()) throw EncoderError("Missing AVC PPS count");
        const auto count = tail[0];
        tail = tail.subspan(1);
        readParameters(count);
    }

    void normalize(IMFSample &sample, std::vector<AccessUnit> &results) {
        ComPtr<IMFMediaBuffer> buffer;
        check(sample.ConvertToContiguousBuffer(&buffer), "H264 sample buffer");
        BufferLock bytes(*buffer.Get());
        if (bytes.length == 0 || bytes.length > kMaxBuffer)
            throw EncoderError("Unexpected H264 sample size");
        Bytes data(bytes.data, bytes.length);
        auto nals = annexBNals(data);
        if (nals.empty()) nals = lengthNals(data, lengthPrefix);
        if (nals.empty()) throw EncoderError("Unrecognized H264 bitstream framing");
        bool hasFrame = false, idr = false;
        for (auto n : nals) {
            const auto type = n[0] & 31;
            if ((n[0] & 0x80) != 0 || type == 0 || type >= 24)
                throw EncoderError("Invalid H264 NAL header");
            remember(n);
            hasFrame |= type >= 1 && type <= 5;
            idr |= type == 5;
        }
        if (!hasFrame) return;
        if (idr) {
            if (sps.empty() || pps.empty()) refreshHeader();
            if (sps.empty() || pps.empty()) throw EncoderError("Missing H264 IDR parameter sets");
            gotIdr = true;
        } else if (!gotIdr) {
            throw EncoderError("H264 stream did not start with IDR");
        }
        LONGLONG timestamp = 0;
        check(sample.GetSampleTime(&timestamp), "H264 output timestamp");
        if (pending.empty() || timestamp != pending.front().pts)
            throw EncoderError("H264 output PTS is not the oldest accepted input PTS");
        const auto inputSample = pending.front();
        pending.pop_front();
        AccessUnit au{{}, inputSample.index, idr, timestamp};
        au.bytes.reserve(data.size() + (idr ? sps.size() + pps.size() + 8 : 0));
        // Keep a leading access-unit delimiter first, if the MFT emits one.
        auto first = nals.begin();
        if (((*first)[0] & 31) == 9) appendNal(au.bytes, *first++);
        if (idr) {
            appendNal(au.bytes, sps);
            appendNal(au.bytes, pps);
        }
        for (; first != nals.end(); ++first) {
            const auto type = (*first)[0] & 31;
            if (type != 7 && type != 8) appendNal(au.bytes, *first);
        }
        results.push_back(std::move(au));
    }

    void takeOutput(std::vector<AccessUnit> &results) {
        for (unsigned attempt = 0; attempt < 12; ++attempt) {
            ComPtr<IMFSample> ours;
            if ((outputInfo.dwFlags & MFT_OUTPUT_STREAM_PROVIDES_SAMPLES) == 0) {
                ComPtr<IMFMediaBuffer> buffer;
                check(MFCreateSample(&ours), "H264 output sample allocation");
                const auto size = std::max(outputInfo.cbSize, 65536UL);
                if (size > kMaxBuffer) throw EncoderError("H264 output buffer too large");
                if (outputInfo.cbAlignment != 0)
                    check(MFCreateAlignedMemoryBuffer(size, outputInfo.cbAlignment - 1, &buffer),
                          "H264 aligned output buffer allocation");
                else
                    check(MFCreateMemoryBuffer(size, &buffer), "H264 output buffer allocation");
                check(ours->AddBuffer(buffer.Get()), "H264 output sample buffer");
            }
            MFT_OUTPUT_DATA_BUFFER out{output, ours.Get(), 0, nullptr};
            DWORD status = 0;
            const HRESULT hr = mft->ProcessOutput(0, 1, &out, &status);
            ComPtr<IMFCollection> events;
            events.Attach(out.pEvents);
            ComPtr<IMFSample> sample;
            if (out.pSample == ours.Get()) sample = std::move(ours);
            else sample.Attach(out.pSample);
            if (hr == MF_E_TRANSFORM_NEED_MORE_INPUT) return;
            check(hr, "H264 ProcessOutput");
            if ((out.dwStatus & MFT_OUTPUT_DATA_BUFFER_NO_SAMPLE) == MFT_OUTPUT_DATA_BUFFER_NO_SAMPLE)
                continue;
            if (!sample) throw EncoderError("Missing H264 output sample");
            normalize(*sample.Get(), results);
        }
        throw EncoderError("Excessive H264 output latency");
    }
};

H264Encoder::H264Encoder(unsigned level) : H264Encoder(kSyntheticFormat, level) {}
H264Encoder::H264Encoder(VideoFormat format, unsigned level) : impl_(std::make_unique<Impl>(format, level)) {}
H264Encoder::~H264Encoder() = default;

std::vector<AccessUnit> H264Encoder::encode(std::uint32_t index, bool requestIdr) {
    if (!impl_->legacy) throw EncoderError("Legacy synthetic frame requested for non-legacy format");
    return encodeFrame({}, index, frameTime(index, impl_->format.fps, kMfTimebase), requestIdr);
}

std::vector<AccessUnit> H264Encoder::encodeNv12(Bytes source, std::uint32_t index, bool requestIdr) {
    if (source.size() != impl_->format.nv12Bytes()) throw EncoderError("Incorrect NV12 frame size");
    return encodeFrame(source, index, frameTime(index, impl_->format.fps, kMfTimebase), requestIdr);
}

std::vector<AccessUnit> H264Encoder::encodeNv12At(Bytes source, std::uint32_t index, std::int64_t pts, bool requestIdr) {
    if (source.size() != impl_->format.nv12Bytes()) throw EncoderError("Incorrect NV12 frame size");
    return encodeFrame(source, index, pts, requestIdr);
}

std::vector<AccessUnit> H264Encoder::encodeFrame(Bytes source, std::uint32_t index, std::int64_t pts, bool requestIdr) {
    auto &enc = *impl_;
    if (pts < 0 || pts <= enc.lastInput || enc.pending.size() >= 16)
        throw EncoderError("Invalid or excessive in-flight input PTS");
    const auto timestamp = pts;
    const auto duration = frameTime(index + 1, enc.format.fps, kMfTimebase) -
                          frameTime(index, enc.format.fps, kMfTimebase);
    const auto size = static_cast<DWORD>(enc.format.nv12Bytes());
    ComPtr<IMFSample> sample;
    ComPtr<IMFMediaBuffer> buffer;
    check(MFCreateSample(&sample), "NV12 sample allocation");
    check(MFCreateMemoryBuffer(size, &buffer), "NV12 buffer allocation");
    BufferLock pixels(*buffer.Get());
    if (source.empty()) paintNv12(pixels.data, index);
    else std::memcpy(pixels.data, source.data(), size);
    pixels.unlock();
    check(buffer->SetCurrentLength(size), "NV12 buffer length");
    check(sample->AddBuffer(buffer.Get()), "NV12 sample buffer");
    check(sample->SetSampleTime(timestamp), "NV12 sample timestamp");
    check(sample->SetSampleDuration(duration), "NV12 sample duration");
    if (requestIdr) {
        if (FAILED(setUInt32(*enc.codec.Get(), CODECAPI_AVEncVideoForceKeyFrame, 1))) {
            VARIANT force{};
            force.vt = VT_BOOL;
            force.boolVal = VARIANT_TRUE;
            enc.codec->SetValue(&CODECAPI_AVEncVideoForceKeyFrame, &force);
        }
    }
    std::vector<AccessUnit> results;
    HRESULT hr = enc.mft->ProcessInput(enc.input, sample.Get(), 0);
    if (hr == MF_E_NOTACCEPTING) {
        enc.takeOutput(results);
        hr = enc.mft->ProcessInput(enc.input, sample.Get(), 0);
    }
    check(hr, "H264 ProcessInput");
    enc.pending.push_back({index, pts});
    enc.lastInput = pts;
    enc.takeOutput(results);
    return results;
}

void H264Encoder::verifyDesktopPreset(VideoFormat format, unsigned level) {
    H264Encoder encoder(format, level);
    std::vector<std::uint8_t> nv12(format.nv12Bytes(), 128);
    bool idr = false;
    for (unsigned i = 0; i < 4; ++i)
        for (const auto &unit : encoder.encodeNv12(nv12, i, i == 0)) idr |= unit.idr;
    if (!idr) throw EncoderError("MF preset preflight produced no verified IDR");
}

} // namespace probe
