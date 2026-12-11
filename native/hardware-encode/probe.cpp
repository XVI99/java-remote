#include "hardware_h264.hpp"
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
#include <string>
#include <thread>

using namespace hardware_encode;
namespace {
using Microsoft::WRL::ComPtr;
void check(HRESULT hr, const char* stage) { if (FAILED(hr)) throw Error(stage, hr); }
void must(bool okay, const char* stage) { if (!okay) throw Error(stage, E_FAIL); }
class Decoder {
    Config config_;
    ComPtr<IMFTransform> mft_;
    MFT_OUTPUT_STREAM_INFO info_{};
    void outputType() {
        for (DWORD i = 0; i < 64; ++i) {
            ComPtr<IMFMediaType> output;
            auto hr = mft_->GetOutputAvailableType(0, i, &output);
            if (hr == MF_E_NO_MORE_TYPES) break;
            check(hr, "decoder output types");
            GUID subtype{};
            if (FAILED(output->GetGUID(MF_MT_SUBTYPE, &subtype)) || subtype != MFVideoFormat_NV12) continue;
            UINT32 w = 0, h = 0;
            check(MFGetAttributeSize(output.Get(), MF_MT_FRAME_SIZE, &w, &h), "decoded size");
            must(w >= config_.width && h >= config_.height && w <= (config_.width + 15) / 16 * 16 &&
                 h <= (config_.height + 15) / 16 * 16, "wrong decoded dimensions");
            if (w != config_.width || h != config_.height) {
                MFVideoArea crop{};
                check(output->GetBlob(MF_MT_MINIMUM_DISPLAY_APERTURE, reinterpret_cast<UINT8*>(&crop), sizeof(crop), nullptr), "decoder display aperture");
                must(crop.Area.cx == static_cast<LONG>(config_.width) && crop.Area.cy == static_cast<LONG>(config_.height), "decoded crop mismatch");
            }
            check(mft_->SetOutputType(0, output.Get(), 0), "decoder NV12 output");
            check(mft_->GetOutputStreamInfo(0, &info_), "decoder stream info");
            return;
        }
        throw Error("no software decoder NV12 output", E_FAIL);
    }
    void output() {
        for (unsigned i = 0; i < 64; ++i) {
            ComPtr<IMFSample> allocated;
            if (!(info_.dwFlags & MFT_OUTPUT_STREAM_PROVIDES_SAMPLES)) {
                ComPtr<IMFMediaBuffer> buffer;
                check(MFCreateSample(&allocated), "decoder sample");
                const auto padded = ((config_.width + 15) / 16 * 16) * ((config_.height + 15) / 16 * 16) * 3 / 2;
                check(MFCreateAlignedMemoryBuffer(std::max(info_.cbSize, static_cast<DWORD>(padded)), info_.cbAlignment ? info_.cbAlignment - 1 : 0, &buffer), "decoder buffer");
                check(allocated->AddBuffer(buffer.Get()), "decoder sample buffer");
            }
            MFT_OUTPUT_DATA_BUFFER out{0, allocated.Get(), 0, nullptr}; DWORD status = 0;
            const auto hr = mft_->ProcessOutput(0, 1, &out, &status);
            ComPtr<IMFCollection> extra; extra.Attach(out.pEvents);
            ComPtr<IMFSample> sample;
            if (out.pSample == allocated.Get()) sample = std::move(allocated); else sample.Attach(out.pSample);
            if (hr == MF_E_TRANSFORM_NEED_MORE_INPUT) return;
            if (hr == MF_E_TRANSFORM_STREAM_CHANGE) { outputType(); continue; }
            check(hr, "decoder ProcessOutput"); must(sample != nullptr, "no decoded sample");
            LONGLONG time = 0;
            check(sample->GetSampleTime(&time), "decoded PTS"); pts.push_back(time);
            ComPtr<IMFMediaBuffer> buffer;
            check(sample->ConvertToContiguousBuffer(&buffer), "decoded contiguous pixels");
            BYTE* bytes = nullptr; DWORD length = 0;
            check(buffer->Lock(&bytes, nullptr, &length), "decoded pixel lock");
            std::uint64_t hash = 14695981039346656037ull;
            const auto luma = std::min(length, DWORD(config_.width * config_.height));
            for (DWORD n = 0; n < luma; ++n) hash = (hash ^ bytes[n]) * 1099511628211ull;
            check(buffer->Unlock(), "decoded pixel unlock");
            must(luma == config_.width * config_.height, "short decoded image"); hashes.insert(hash);
        }
        throw Error("decoder output loop bound", E_FAIL);
    }
public:
    std::vector<std::int64_t> pts;
    std::set<std::uint64_t> hashes;
    explicit Decoder(const Config& config) : config_(config) {
        // Software DECODE is intentional validation; never used as the hardware encoder.
        check(CoCreateInstance(__uuidof(CMSH264DecoderMFT), nullptr, CLSCTX_INPROC_SERVER, IID_PPV_ARGS(&mft_)), "software validation decoder activation");
        ComPtr<IMFMediaType> input; check(MFCreateMediaType(&input), "decoder input type");
        check(input->SetGUID(MF_MT_MAJOR_TYPE, MFMediaType_Video), "decoder major");
        check(input->SetGUID(MF_MT_SUBTYPE, MFVideoFormat_H264), "decoder H264");
        check(MFSetAttributeSize(input.Get(), MF_MT_FRAME_SIZE, config.width, config.height), "decoder size");
        check(MFSetAttributeRatio(input.Get(), MF_MT_FRAME_RATE, config.fps, 1), "decoder rate");
        check(mft_->SetInputType(0, input.Get(), 0), "decoder input"); outputType();
        check(mft_->ProcessMessage(MFT_MESSAGE_NOTIFY_BEGIN_STREAMING, 0), "decoder streaming");
        check(mft_->ProcessMessage(MFT_MESSAGE_NOTIFY_START_OF_STREAM, 0), "decoder start");
    }
    void decode(const EncodedUnit& unit, unsigned fps) {
        ComPtr<IMFSample> sample; ComPtr<IMFMediaBuffer> buffer;
        check(MFCreateSample(&sample), "decode sample");
        check(MFCreateMemoryBuffer(static_cast<DWORD>(unit.annexB.size()), &buffer), "decode input buffer");
        BYTE* raw = nullptr; check(buffer->Lock(&raw, nullptr, nullptr), "decode input lock");
        std::memcpy(raw, unit.annexB.data(), unit.annexB.size()); check(buffer->Unlock(), "decode input unlock");
        check(buffer->SetCurrentLength(static_cast<DWORD>(unit.annexB.size())), "decode input length");
        check(sample->AddBuffer(buffer.Get()), "decode sample buffer");
        check(sample->SetSampleTime(unit.pts100ns), "decode input PTS");
        check(sample->SetSampleDuration(10000000 / fps), "decode duration");
        if (unit.idr) check(sample->SetUINT32(MFSampleExtension_CleanPoint, TRUE), "decode clean point");
        auto hr = mft_->ProcessInput(0, sample.Get(), 0);
        if (hr == MF_E_NOTACCEPTING) { output(); hr = mft_->ProcessInput(0, sample.Get(), 0); }
        check(hr, "decoder ProcessInput"); output();
    }
    void finish() {
        check(mft_->ProcessMessage(MFT_MESSAGE_NOTIFY_END_OF_STREAM, 0), "decoder end");
        check(mft_->ProcessMessage(MFT_MESSAGE_COMMAND_DRAIN, 0), "decoder drain"); output();
    }
};
void paint(std::vector<std::uint8_t>& nv12, const Config& c, unsigned index) {
    auto* uv = nv12.data() + std::size_t(c.width) * c.height;
    std::memset(uv, 128, std::size_t(c.width) * c.height / 2);
    for (unsigned y = 0; y < c.height; ++y)
        std::memset(nv12.data() + std::size_t(y) * c.width, 24 + (y / 8 + index) % 180, c.width);
    const unsigned x = (index * 14) % (c.width - 128) & ~1u;
    const unsigned y = (index * 6) % (c.height - 128) & ~1u;
    for (unsigned row = y; row < y + 128; ++row)
        std::memset(nv12.data() + std::size_t(row) * c.width + x, 220, 128);
    for (unsigned bit = 0; bit < 20; ++bit)
        for (unsigned row = 8; row < 24; ++row)
            std::memset(nv12.data() + std::size_t(row) * c.width + 8 + bit * 16,
                        index & (1u << bit) ? 230 : 20, 12);
}
void printEvidence(const Evidence& e) {
    std::printf("hardware=%ls clsid=%ls hardwareUrl=%ls attrLuid=%d:%016llX\n",
                e.transform.name.c_str(), e.transform.clsid.c_str(), e.transform.hardwareUrl.c_str(),
                e.transform.hasAdapterLuid, e.transform.adapterLuid);
    std::printf("adapter=%ls boundLuid=%016llX vendor=%04X device=%04X d3d11Aware=%d async=%d managerBound=%d currentTypes=%d bitrate=%u fps=%u level=%u spsValidated=%d\n",
                e.adapter.name.c_str(), e.adapter.luid, e.adapter.vendorId, e.adapter.deviceId,
                e.d3d11Aware, e.asynchronous, e.deviceManagerBound, e.currentTypesValidated,
                e.currentBitrate, e.currentFps, e.currentLevel, e.spsValidated);
    for (const auto& control : e.controls) std::printf(" control %s\n", control.c_str());
}
} // namespace
int main(int argc, char** argv) {
    std::setvbuf(stdout, nullptr, _IONBF, 0);
    bool initialized = false;
    try {
        Runtime runtime;
        const auto hardware = enumerateHardwareH264();
        if (argc == 1 || std::string(argv[1]) == "--enumerate") {
            std::printf("MFTEnumEx hardware|sortandfilter flags=0x44 H264 count=%zu\n", hardware.size());
            for (const auto& m : hardware) std::printf("name=%ls clsid=%ls hardwareUrl=%ls adapterAttr=%d luid=%016llX\n", m.name.c_str(), m.clsid.c_str(), m.hardwareUrl.c_str(), m.hasAdapterLuid, m.adapterLuid);
            for (const auto& a : enumerateAdapters()) std::printf("adapter=%ls luid=%016llX vendor=%04X device=%04X flags=%X\n", a.name.c_str(), a.luid, a.vendorId, a.deviceId, a.flags);
            return 0;
        }
        if (argc != 10 || std::string(argv[1]) != "--run") {
            std::fprintf(stderr, "Usage: mf-hardware-probe --enumerate | --run width height fps bitrate level luidHex seconds paced0or1\n");
            return 2;
        }
        must(!hardware.empty(), "no registered hardware H264 transform");
        const auto number = [&](int i) { return static_cast<std::uint32_t>(std::stoul(argv[i])); };
        Config config{hardware.front().clsid, std::stoull(argv[7], nullptr, 16), number(2), number(3), number(4), number(5), number(6), 3000};
        const auto seconds = number(8); const bool paced = number(9) != 0;
        must(seconds >= 1 && seconds <= 60, "probe duration must be 1..60 seconds");
        std::printf("REQUEST geometry=%ux%u fps=%u bitrate=%u level=%u LUID=%016llX seconds=%u paced=%d SOURCE=SYNTHETIC_NV12 NO_CAPTURE NO_NETWORK\n",
                    config.width, config.height, config.fps, config.bitrate, config.level, config.adapterLuid, seconds, paced);
        HardwareH264 encoder(config); initialized = true;
        std::printf("STATE=INITIALIZE_ONLY\n"); printEvidence(encoder.evidence());
        std::vector<std::uint8_t> pixels(std::size_t(config.width) * config.height * 3 / 2);
        std::vector<EncodedUnit> units;
        const unsigned count = config.fps * seconds;
        units.reserve(count);
        std::vector<std::int64_t> expected;
        std::size_t totalBytes = 0; unsigned idrs = 0;
        std::vector<double> latencies;
        const auto start = std::chrono::steady_clock::now();
        const auto collect = [&](std::vector<EncodedUnit> result) {
            for (auto& unit : result) {
                must(units.size() < expected.size() && unit.pts100ns == expected[units.size()], "encoder did not preserve exact input PTS");
                totalBytes += unit.annexB.size(); must(totalBytes <= 128 * 1024 * 1024, "probe encoded storage bound");
                idrs += unit.idr; units.push_back(std::move(unit));
            }
        };
        for (unsigned index = 0; index < count; ++index) {
            if (paced) std::this_thread::sleep_until(start + std::chrono::nanoseconds(std::int64_t(index) * 1000000000 / config.fps));
            paint(pixels, config, index);
            const auto pts = 1234567 + std::int64_t(index) * 10000000 / config.fps + (index % 2) * 5;
            expected.push_back(pts);
            const auto before = std::chrono::steady_clock::now();
            collect(encoder.encodeNv12(pixels, pts, index % config.fps == 0 || index == 7));
            latencies.push_back(std::chrono::duration<double, std::milli>(std::chrono::steady_clock::now() - before).count());
        }
        collect(encoder.drain());
        const auto elapsed = std::chrono::duration<double>(std::chrono::steady_clock::now() - start).count();
        must(units.size() == count && idrs >= 1 && units.front().idr, "encoder output frame count/initial IDR mismatch");
        must(encoder.evidence().spsValidated, "emitted SPS not validated");
        std::sort(latencies.begin(), latencies.end());
        std::printf("ENCODE input=%u output=%zu elapsedSec=%.6f actualThroughputFps=%.3f targetFps=%u bytes=%zu streamMbps=%.3f idrs=%u submitP50Ms=%.3f submitP95Ms=%.3f submitMaxMs=%.3f\n",
                    count, units.size(), elapsed, units.size() / elapsed, config.fps, totalBytes,
                    totalBytes * 8.0 / seconds / 1000000, idrs, latencies[latencies.size()/2],
                    latencies[latencies.size()*95/100], latencies.back());
        Decoder decoder(config);
        const auto decodeStart = std::chrono::steady_clock::now();
        for (const auto& unit : units) decoder.decode(unit, config.fps);
        decoder.finish();
        const auto decodeElapsed = std::chrono::duration<double>(std::chrono::steady_clock::now() - decodeStart).count();
        must(decoder.pts.size() == expected.size(), "decoded frame count mismatch");
        std::int64_t maximumDecoderPtsError = 0;
        for (std::size_t i = 0; i < expected.size(); ++i) {
            const auto error = std::abs(decoder.pts[i] - expected[i]);
            maximumDecoderPtsError = std::max(maximumDecoderPtsError, error);
            must(error <= 1000 && (!i || decoder.pts[i] > decoder.pts[i - 1]),
                 "software decoder PTS error exceeds documented 100us tolerance");
        }
        // Encoder PTS equality was already checked exactly above. The Windows software
        // validation decoder may round IDR presentation times using SPS VUI clock units.
        must(decoder.hashes.size() >= count / 2, "insufficient distinct decoded synthetic images");
        std::printf("DECODE frames=%zu distinctImages=%zu encoderExactPts=1 decoderMaxPtsError100ns=%lld decoderTolerance100ns=1000 geometry=%ux%u elapsedSec=%.6f softwareValidationOnly=1\n",
                    decoder.pts.size(), decoder.hashes.size(), maximumDecoderPtsError, config.width, config.height, decodeElapsed);
        const bool rateMet = units.size() / elapsed >= config.fps * 0.95;
        std::printf("STATE=%s target=%u measured=%.3f localSyntheticOnly=1 receiverUntouched=1 screenUntouched=1 NOT_END_TO_END_ACCEPTANCE\n",
                    rateMet ? (paced ? "TIMED_SUSTAINED_OUTPUT" : "OFFLINE_THROUGHPUT_SUPPORTED") : "OUTPUT_VALID_BUT_TARGET_NOT_MET",
                    config.fps, units.size() / elapsed);
        return rateMet ? 0 : 3;
    } catch (const std::exception& error) {
        std::fprintf(stderr, "STATE=%s error=%s\n", initialized ? "INITIALIZE_ONLY_OR_FAILED_OUTPUT_REJECTED" : "UNSUPPORTED_OR_INITIALIZATION_FAILED", error.what());
        return 1;
    }
}
