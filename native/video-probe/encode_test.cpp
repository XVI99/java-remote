#include "h264_encoder.hpp"
#include "video_pixels.hpp"
#include "bounded_pacing.hpp"

#include <windows.h>
#include <mfapi.h>
#include <mferror.h>
#include <mfidl.h>
#include <mftransform.h>
#include <wmcodecdsp.h>
#include <wrl/client.h>

#include <algorithm>
#include <chrono>
#include <cstdio>
#include <cstring>
#include <set>
#include <string_view>

namespace {
using Microsoft::WRL::ComPtr;

void require(bool ok, const char *message) {
    if (!ok) throw std::runtime_error(message);
}
void checked(HRESULT hr, const char *stage) {
    if (SUCCEEDED(hr)) return;
    std::fprintf(stderr, "offline decode: %s (0x%08lX)\n", stage, static_cast<unsigned long>(hr));
    throw std::runtime_error("Windows H264 software decoder operation failed");
}

class Decoder {
public:
    explicit Decoder(probe::VideoFormat format = probe::kSyntheticFormat) : format_(format) {
        checked(CoCreateInstance(__uuidof(CMSH264DecoderMFT), nullptr, CLSCTX_INPROC_SERVER,
                                 IID_PPV_ARGS(&mft_)), "activation");
        ComPtr<IMFMediaType> input;
        checked(MFCreateMediaType(&input), "input allocation");
        checked(input->SetGUID(MF_MT_MAJOR_TYPE, MFMediaType_Video), "type");
        checked(input->SetGUID(MF_MT_SUBTYPE, MFVideoFormat_H264), "H264 subtype");
        checked(MFSetAttributeSize(input.Get(), MF_MT_FRAME_SIZE, format_.width, format_.height), "size");
        checked(MFSetAttributeRatio(input.Get(), MF_MT_FRAME_RATE, format_.fps, 1), "rate");
        checked(mft_->SetInputType(0, input.Get(), 0), "set input");
        setOutput();
        checked(mft_->ProcessMessage(MFT_MESSAGE_NOTIFY_BEGIN_STREAMING, 0), "begin streaming");
        checked(mft_->ProcessMessage(MFT_MESSAGE_NOTIFY_START_OF_STREAM, 0), "start stream");
    }

    void decode(const probe::AccessUnit &au) {
        ComPtr<IMFSample> sample;
        ComPtr<IMFMediaBuffer> buffer;
        checked(MFCreateSample(&sample), "sample allocation");
        const auto size = static_cast<DWORD>(au.bytes.size());
        checked(MFCreateMemoryBuffer(size, &buffer), "buffer allocation");
        BYTE *bytes = nullptr;
        checked(buffer->Lock(&bytes, nullptr, nullptr), "lock input");
        std::memcpy(bytes, au.bytes.data(), size);
        checked(buffer->Unlock(), "unlock input");
        checked(buffer->SetCurrentLength(size), "length");
        checked(sample->AddBuffer(buffer.Get()), "sample buffer");
        checked(sample->SetSampleTime(au.pts), "time");
        checked(sample->SetSampleDuration(probe::kMfTimebase / format_.fps), "duration");
        if (au.idr) checked(sample->SetUINT32(MFSampleExtension_CleanPoint, TRUE), "clean point");
        checked(mft_->ProcessInput(0, sample.Get(), 0), "ProcessInput");
        takeOutput();
    }

    void finish() {
        checked(mft_->ProcessMessage(MFT_MESSAGE_NOTIFY_END_OF_STREAM, 0), "end of input");
        checked(mft_->ProcessMessage(MFT_MESSAGE_COMMAND_DRAIN, 0), "drain");
        takeOutput();
    }

    std::set<std::uint64_t> pictures;
    unsigned frames = 0;
    probe::SourceSize display{};

private:
    void setOutput() {
        for (DWORD i = 0; i < 64; ++i) {
            ComPtr<IMFMediaType> output;
            const auto hr = mft_->GetOutputAvailableType(0, i, &output);
            if (hr == MF_E_NO_MORE_TYPES) break;
            checked(hr, "get output type");
            GUID subtype{};
            if (FAILED(output->GetGUID(MF_MT_SUBTYPE, &subtype)) || subtype != MFVideoFormat_NV12) continue;
            UINT32 width = 0, height = 0;
            checked(MFGetAttributeSize(output.Get(), MF_MT_FRAME_SIZE, &width, &height), "get decoded size");
            if (width != format_.width || height != format_.height) {
                MFVideoArea crop{};
                checked(output->GetBlob(MF_MT_MINIMUM_DISPLAY_APERTURE,
                                        reinterpret_cast<UINT8 *>(&crop), sizeof(crop), nullptr), "crop");
                require(crop.Area.cx == static_cast<LONG>(format_.width) &&
                        crop.Area.cy == static_cast<LONG>(format_.height), "decoded aperture");
            }
            require(width >= format_.width && width <= format_.macroblocksWide() * 16 &&
                    height >= format_.height && height <= format_.macroblocksHigh() * 16, "decoded dimensions");
            display = {format_.width, format_.height};
            checked(mft_->SetOutputType(0, output.Get(), 0), "set NV12 output type");
            checked(mft_->GetOutputStreamInfo(0, &info_), "output stream info");
            return;
        }
        throw std::runtime_error("No NV12 software decoder output type");
    }

    void takeOutput() {
        for (unsigned i = 0; i < 64; ++i) {
            ComPtr<IMFSample> allocated;
            if ((info_.dwFlags & MFT_OUTPUT_STREAM_PROVIDES_SAMPLES) == 0) {
                ComPtr<IMFMediaBuffer> buffer;
                checked(MFCreateSample(&allocated), "output sample allocation");
                const DWORD paddedNv12 = format_.macroblocks() * 16 * 16 * 3 / 2;
                checked(MFCreateAlignedMemoryBuffer(std::max(info_.cbSize, paddedNv12),
                                                    info_.cbAlignment ? info_.cbAlignment - 1 : 0, &buffer),
                        "output buffer allocation");
                checked(allocated->AddBuffer(buffer.Get()), "output sample buffer");
            }
            MFT_OUTPUT_DATA_BUFFER out{0, allocated.Get(), 0, nullptr};
            DWORD result = 0;
            const auto hr = mft_->ProcessOutput(0, 1, &out, &result);
            ComPtr<IMFCollection> events;
            events.Attach(out.pEvents);
            ComPtr<IMFSample> sample;
            if (out.pSample == allocated.Get()) sample = std::move(allocated);
            else sample.Attach(out.pSample);
            if (hr == MF_E_TRANSFORM_NEED_MORE_INPUT) return;
            if (hr == MF_E_TRANSFORM_STREAM_CHANGE) { setOutput(); continue; }
            checked(hr, "ProcessOutput");
            require(sample != nullptr, "missing decode output sample");
            ComPtr<IMFMediaBuffer> buffer;
            checked(sample->ConvertToContiguousBuffer(&buffer), "decoder output buffer");
            BYTE *bytes = nullptr;
            DWORD length = 0;
            checked(buffer->Lock(&bytes, nullptr, &length), "lock decoded pixels");
            std::uint64_t hash = 14695981039346656037ull;
            const auto luma = std::min(length, static_cast<DWORD>(format_.width * format_.height));
            for (DWORD p = 0; p < luma; ++p) hash = (hash ^ bytes[p]) * 1099511628211ull;
            checked(buffer->Unlock(), "unlock decoded pixels");
            require(luma == format_.width * format_.height, "short decoded frame");
            pictures.insert(hash);
            ++frames;
        }
        throw std::runtime_error("unexpected decoder output count");
    }

    const probe::VideoFormat format_;
    ComPtr<IMFTransform> mft_;
    MFT_OUTPUT_STREAM_INFO info_{};
};

void verifyHd(probe::VideoFormat format, unsigned level, bool irregular = false) {
    probe::H264Encoder encoder(format, level);
    Decoder decoder(format);
    const probe::SourceSize size = probe::kLoopbackSource;
    const probe::Nv12Scaler scaler(size, format);
    std::vector<std::uint32_t> bgra(std::size_t(size.width) * size.height);
    std::vector<std::uint8_t> nv12(format.nv12Bytes());
    constexpr unsigned samples = 45, keyframe = 8;
    unsigned encoded = 0, idrs = 0;
    std::vector<std::int64_t> expectedPts;
    std::size_t bytes = 0;
    bool forced = false;
    unsigned profile = 0, constraints = 0, actualLevel = 0;
    auto encodeTime = std::chrono::steady_clock::duration::zero();
    for (unsigned i = 0; i < samples; ++i) {
        const auto start = std::chrono::steady_clock::now();
        probe::paintTestBgra(bgra, size, i);
        scaler.convert(bgra, size.width, nv12);
        const auto pts = probe::frameTime(i,format.fps,probe::kMfTimebase) +
                         (irregular ? std::int64_t(i / 4) * 270'000 + 1'230'000 : 0);
        expectedPts.push_back(pts);
        const auto units = encoder.encodeNv12At(nv12, i, pts, i % 15 == 0 || i == keyframe);
        encodeTime += std::chrono::steady_clock::now() - start;
        for (const auto &au : units) {
            require(au.index == encoded++, "HD encoder reordered sample indices");
            require(au.pts == expectedPts.at(au.index), "MF output did not preserve irregular capture PTS");
            unsigned mask = 0;
            for (const auto nal : probe::annexBNals(au.bytes)) {
                switch (nal[0] & 31) {
                case 7: {
                    require(nal.size() >= 4, "short HD SPS");
                    profile = nal[1]; constraints = nal[2]; actualLevel = nal[3];
                    const auto visible = probe::avcSpsSize(nal);
                    require(visible && visible->width == format.width && visible->height == format.height,
                            "SPS does not carry exact negotiated visible HD size");
                    mask |= 1;
                    break;
                }
                case 8: mask |= 2; break;
                case 5: require((mask & 3) == 3, "HD IDR preceded SPS/PPS"); mask |= 4; break;
                case 1: mask |= 8; break;
                }
            }
            require(((mask & 4) != 0) == au.idr && (mask & 12), "HD AU missing VCL or incorrect IDR flag");
            if (au.idr) {
                require(profile == 0x42 && (constraints & 0x4f) == 0x40 && actualLevel <= level &&
                        probe::fitsLevel(format, actualLevel), "HD constrained-baseline profile and level");
                ++idrs;
                forced |= au.index == keyframe;
            }
            bytes += au.bytes.size();
            decoder.decode(au);
        }
    }
    decoder.finish();
    require(encoded >= samples - 2 && decoder.frames == encoded && decoder.pictures.size() >= samples - 4 &&
            decoder.display.width == format.width && decoder.display.height == format.height && idrs >= 3 && forced,
            "HD decode lost pictures or expected IDRs");
    std::printf("offline HD %ux%u @ %u fps, bitrate target %u: encoded=%u decoded=%u distinct=%zu IDRs=%u bytes=%zu SPS=%02x%02x%02x; synth/convert/encode %.2f fps\n",
                format.width, format.height, format.fps, format.bitrate, encoded, decoder.frames, decoder.pictures.size(),
                idrs, bytes, profile, constraints, actualLevel, samples / std::chrono::duration<double>(encodeTime).count());
}
void budgetCases() {
    // Deterministic generated NV12 only. Distinguish desktop-like text/windows
    // from the deliberately complex gradient/stripe legacy test card and noise.
    for (const auto rate : {2'000'000u,8'000'000u,30'000'000u}) {
        const probe::VideoFormat f{1920,1080,30,rate};
        const probe::SourceSize source{f.width,f.height};
        for (unsigned kind=0;kind<3;++kind) {
            probe::H264Encoder encoder(f,rate==30'000'000?41:40);
            std::vector<std::uint8_t> pixels(f.nv12Bytes(),128);
            std::vector<std::uint32_t> bgra(std::size_t(f.width)*f.height);
            const probe::Nv12Scaler scaler(source,f);
            std::size_t largest=0,initial=0,encodedBytes=0,rtpBytes=0;
            bool fits=true;
            unsigned output=0;
            const auto config=std::make_shared<rtc::RtpPacketizationConfig>(123,"budget",109,90'000);
            rtc::H264RtpPacketizer packetizer(rtc::NalUnit::Separator::LongStartSequence,config,1100);
            for(unsigned i=0;i<8;++i) {
                if(kind==0) {
                    std::fill(pixels.begin(),pixels.end(),128);
                    for(unsigned y=0;y<f.height;++y)for(unsigned x=0;x<f.width;++x) {
                        auto luma=std::uint8_t(y<42?42:90);
                        if(x>80&&x<f.width-80&&y>75&&y<f.height-65)luma=220;
                        if(x>100&&x<1100&&y>110&&y<650&&y%24<9&&x%11<7&&((x/11+y/24)%5)!=0)luma=40;
                        if(x>1250+i*8&&x<1450+i*8&&y>720&&y<900)luma=150;
                        pixels[std::size_t(y)*f.width+x]=luma;
                    }
                } else if(kind==1) {
                    probe::paintTestBgra(bgra,source,i);scaler.convert(bgra,f.width,pixels);
                } else {
                    std::uint32_t random=0x12345678+i;
                    for(auto &b:pixels){random^=random<<13;random^=random>>17;random^=random<<5;b=static_cast<std::uint8_t>(random);}
                }
                for(const auto&au:encoder.encodeNv12(pixels,i,i==0)) {
                    ++output;encodedBytes+=au.bytes.size();
                    const auto*first=reinterpret_cast<const rtc::byte*>(au.bytes.data());
                    rtc::message_vector messages{rtc::make_message(first,first+au.bytes.size())};
                    packetizer.outgoing(messages,[](auto){});
                    std::size_t bytes=0;for(const auto&m:messages)bytes+=m->size();
                    rtpBytes+=bytes;largest=std::max(largest,bytes);if(output==1)initial=bytes;
                    const auto budget=std::uint64_t(rate)*110/100;
                    const auto burst=std::max<std::uint64_t>(2400,budget/800);
                    fits &= bytes<=std::min<std::uint64_t>(1048576,budget*300/8000+burst)&&messages.size()<=2048;
                }
            }
            require(output>=6,"insufficient MF budget samples");
            if(kind==0)require(fits,"desktop-like generated content could not fit bounded budget");
            std::printf("BUDGET 1920x1080/30 target=%u pattern=%s output=%u initialRtpBytes=%zu largestRtpBytes=%zu encodedBytes=%zu rtpBytes=%zu fits300ms=%s\n",
                rate,kind==0?"desktop-like":kind==1?"gradient-stripe-stress":"deterministic-noise",output,
                initial,largest,encodedBytes,rtpBytes,fits?"yes":"no-explicit-send_budget_exceeded");
        }
    }
}

} // namespace

int main(int argc, char **argv) {
    try {
        probe::MfRuntime runtime;
        if (argc == 2 && std::string_view(argv[1]) == "--hd") {
            verifyHd({1920, 1080, 30, 8'000'000}, 40);
            verifyHd({1280, 720, 30, 8'000'000}, 31);
            verifyHd({1728, 1080, 30, 8'000'000}, 40);
            return 0;
        }
        if (argc == 2 && std::string_view(argv[1]) == "--budgets") { budgetCases(); return 0; }
        if (argc == 2 && std::string_view(argv[1]) == "--profiles") {
            for (const auto rate : {2'000'000u,8'000'000u,30'000'000u})
                verifyHd({1280,720,30,rate},rate == 30'000'000 ? 41 : 31,true);
            for (const auto fps : {60u,90u,144u})
                verifyHd({1280,720,fps,8'000'000},fps == 60 ? 32 : 42,true);
            verifyHd({1920,1080,30,30'000'000},41,true);
            verifyHd({1920,1080,60,8'000'000},42,true);
            return 0;
        }
        if (argc != 1) return 2;
        probe::H264Encoder encoder;
        Decoder decoder;
        constexpr unsigned samples = 46;
        unsigned encoded = 0, idrs = 0, periodicIdr = 0;
        std::size_t bytes = 0;
        unsigned profile = 0, constraints = 0, level = 0;
        for (unsigned i = 0; i < samples; ++i) {
            const bool force = i % probe::kGopFrames == 0 || i == 8;
            for (const auto &au : encoder.encode(i, force)) {
                require(au.index == encoded++, "nonconsecutive output frames");
                bytes += au.bytes.size();
                unsigned has = 0;
                for (const auto nal : probe::annexBNals(au.bytes)) {
                    switch (nal[0] & 31) {
                    case 7:
                        require(nal.size() >= 4, "short SPS");
                        profile = nal[1]; constraints = nal[2]; level = nal[3];
                        has |= 1;
                        break;
                    case 8: has |= 2; break;
                    case 5:
                        require((has & 3) == 3, "IDR slice before SPS/PPS");
                        has |= 4;
                        break;
                    }
                }
                require(au.idr == ((has & 4) != 0), "IDR flag disagrees with bytes");
                if (au.idr) {
                    require((has & 7) == 7 && profile == 0x42 && (constraints & 0x4f) == 0x40 && level <= 31,
                            "expected constrained-baseline SPS/PPS/IDR");
                    ++idrs;
                    if (au.index == 8) ++periodicIdr;
                }
                decoder.decode(au);
            }
        }
        decoder.finish();
        require(encoded >= samples - 2 && idrs >= 3 && periodicIdr == 1, "missing real-time frames or forced IDRs");
        require(decoder.frames == encoded && decoder.pictures.size() >= samples - 4, "decoded synthetic card does not change");
        // Exercise the negotiated minimum WebRTC level too.
        probe::H264Encoder lower(probe::kMinH264Level);
        bool lowIdr = false;
        for (unsigned i = 0; i < 4; ++i)
            for (const auto &au : lower.encode(i, i == 0))
                for (const auto n : probe::annexBNals(au.bytes))
                    if ((n[0] & 31) == 7) { require(n[3] <= probe::kMinH264Level, "level 2.2 SPS"); lowIdr = true; }
        require(lowIdr, "missing level 2.2 SPS");
        std::printf("offline NV12 %ux%u @ %u fps: encoded=%u decoded=%u distinct=%zu IDRs=%u bytes=%zu SPS=%02x%02x%02x\n",
                    probe::kWidth, probe::kHeight, probe::kFps, encoded, decoder.frames,
                    decoder.pictures.size(), idrs, bytes, profile, constraints, level);
        return 0;
    } catch (const std::exception &error) {
        std::fprintf(stderr, "offline test: %s\n", error.what());
        return 1;
    }
}
