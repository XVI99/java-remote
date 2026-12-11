#include "hardware_h264.hpp"
#include <windows.h>
#include <cstdio>
#include <cstring>
#include <functional>
#include <string>

using namespace hardware_encode;
namespace {
void must(bool condition, const char* what) { if (!condition) throw std::runtime_error(what); }
unsigned checks = 0;
void rejects(const std::function<void()>& action, const char* what, std::int32_t hr = 0) {
    bool rejected = false;
    try { action(); } catch (const Error& error) {
        rejected = !hr || error.result() == hr;
    }
    must(rejected, what); ++checks;
}
struct Writer {
    std::vector<unsigned> bits;
    void bit(unsigned value) { bits.push_back(value != 0); }
    void ue(unsigned value) {
        ++value; unsigned shift = 0;
        for (auto copy = value; copy > 1; copy >>= 1) ++shift;
        for (unsigned i = 0; i < shift; ++i) bit(0);
        for (int i = static_cast<int>(shift); i >= 0; --i) bit((value >> i) & 1);
    }
    std::vector<std::uint8_t> sps(unsigned width, unsigned height) {
        ue(0); ue(0); ue(2); ue(1); bit(0); ue((width + 15) / 16 - 1); ue((height + 15) / 16 - 1);
        bit(1); bit(1);
        bit(height % 16 != 0);
        if (height % 16 != 0) { ue(0); ue(0); ue(0); ue((16 - height % 16) / 2); }
        bit(0); bit(1);
        while (bits.size() % 8) bit(0);
        std::vector<std::uint8_t> bytes{0x67, 66, 0xc0, 42};
        unsigned zeros = 0;
        for (std::size_t i = 0; i < bits.size(); i += 8) {
            std::uint8_t value = 0;
            for (unsigned j = 0; j < 8; ++j) value = static_cast<std::uint8_t>((value << 1) | bits[i + j]);
            if (zeros >= 2 && value <= 3) { bytes.push_back(3); zeros = 0; }
            bytes.push_back(value); zeros = value == 0 ? zeros + 1 : 0;
        }
        return bytes;
    }
};
void policyTests() {
    Config good{L"explicit-test-clsid", 1, 1280, 720, 144, 8000000, 42, 3000};
    validateConfig(good); ++checks;
    for (const auto fps : {30u, 60u, 90u, 144u}) { auto c = good; c.fps = fps; validateConfig(c); ++checks; }
    auto bad = good; bad.width = 1920; bad.height = 1080;
    rejects([&] { validateConfig(bad); }, "1080p144 must be rejected");
    bad.fps = 90; rejects([&] { validateConfig(bad); }, "1080p90 must be rejected");
    bad = good; bad.level = 31; rejects([&] { validateConfig(bad); }, "720p144 level31 must be rejected");
    bad = good; bad.width = 1279; rejects([&] { validateConfig(bad); }, "odd NV12 width must be rejected");
    bad = good; bad.fps = 59; rejects([&] { validateConfig(bad); }, "unsupported FPS cannot be silently clamped");
    bad = good; bad.bitrate = 500000000; rejects([&] { validateConfig(bad); }, "500M must be rejected");
    bad = good; bad.adapterLuid = 0; rejects([&] { validateConfig(bad); }, "unspecified adapter must be rejected");
    bad = good; bad.transformClsid.clear(); rejects([&] { validateConfig(bad); }, "unspecified transform must be rejected");
    bad = good; bad.timeoutMs = 0; rejects([&] { validateConfig(bad); }, "unbounded timeout must be rejected");
    auto sps = Writer{}.sps(1280, 720);
    auto parsed = parseBaselineSps(sps);
    must(parsed.profile == 66 && parsed.constraints == 0xc0 && parsed.level == 42 && parsed.width == 1280 && parsed.height == 720, "720p SPS"); ++checks;
    sps = Writer{}.sps(1920, 1080); parsed = parseBaselineSps(sps);
    must(parsed.width == 1920 && parsed.height == 1080, "1080p SPS crop"); ++checks;
    for (unsigned size = 0; size < 5; ++size)
        rejects([&] { parseBaselineSps(std::span(sps).first(size)); }, "truncated SPS must be rejected");
    sps[2] = 0; rejects([&] { parseBaselineSps(sps); }, "non-constrained profile must be rejected");
    sps[2] = 0xc0; sps[1] = 77;
    rejects([&] { parseBaselineSps(sps); }, "Main profile must be rejected");
    for (const auto geometry : {std::pair{1920u,1080u}, std::pair{640u,480u}, std::pair{960u,720u}}) {
        auto c = good; c.width = geometry.first; c.height = geometry.second; c.fps = 30;
        rejects([&] { HardwareH264 encoder(c); }, "unverified geometry must reject before runtime/device activation", static_cast<std::int32_t>(E_NOTIMPL));
    }
    const std::vector<std::uint8_t> annex{0,0,0,1,0x67,66,0xc0,42,0x80,0,0,1,0x68,0x80};
    const auto nals = annexBNals(annex);
    must(nals.size() == 2 && nals[0].front() == 0x67 && nals[1].front() == 0x68, "mixed Annex B prefixes"); ++checks;
    must(annexBNals({}).empty(), "empty Annex B"); ++checks;
}
void hardwareTests(std::uint64_t luid) {
    Runtime runtime;
    auto transforms = enumerateHardwareH264(); must(!transforms.empty(), "no hardware MFT for explicit hardware test");
    Config config{transforms.front().clsid, luid, 1280, 720, 60, 8000000, 32, 3000};
    std::vector<std::uint8_t> pixels(std::size_t(config.width) * config.height * 3 / 2, 128);
    for (unsigned cycle = 0; cycle < 5; ++cycle) {
        HardwareH264 encoder(config);
        must(encoder.pollOutput(10).empty(), "ordinary empty poll must not fail the stream"); ++checks;
        unsigned count = 0;
        const auto consume = [&](std::vector<EncodedUnit> units) {
            for (const auto& unit : units) {
                must(unit.pts100ns == 55555 + static_cast<std::int64_t>(count) * 166667, "lifecycle exact original PTS");
                must(!annexBNals(unit.annexB).empty(), "lifecycle Annex B");
                if (count == 0 || count == 7) must(unit.idr, "forced IDR must be honored");
                ++count;
            }
        };
        for (unsigned i = 0; i < 12; ++i) {
            std::memset(pixels.data(), 32 + i * 8, std::size_t(config.width) * config.height);
            consume(encoder.encodeNv12(pixels, 55555 + std::int64_t(i) * 166667, i == 0 || i == 7));
            if (i == 0) {
                consume(encoder.pollOutput(250));
                must(count == 1, "first real IDR must be available through bounded non-draining poll"); ++checks;
            }
        }
        consume(encoder.drain());
        must(count == 12, "lifecycle drain count"); ++checks;
        must(encoder.evidence().currentTypesValidated && encoder.evidence().deviceManagerBound && encoder.evidence().spsValidated, "lifecycle evidence"); ++checks;
        rejects([&] { encoder.drain(); }, "second drain must fail");
    }
    {
        HardwareH264 encoder(config); encoder.cancel();
        rejects([&] { encoder.pollOutput(250); }, "cancel must interrupt non-draining output wait", static_cast<std::int32_t>(HRESULT_FROM_WIN32(ERROR_CANCELLED)));
    }
    {
        HardwareH264 encoder(config); encoder.encodeNv12(pixels, 100, true);
        rejects([&] { encoder.encodeNv12(pixels, 100, false); }, "duplicate PTS must be rejected");
    }
    {
        HardwareH264 encoder(config); encoder.cancel();
        rejects([&] { encoder.encodeNv12(pixels, 1, true); }, "cancel before encoding must abort", static_cast<std::int32_t>(HRESULT_FROM_WIN32(ERROR_CANCELLED)));
    }
    {
        auto bad = config; bad.width = 1920; bad.height = 1080; bad.level = 42;
        rejects([&] { HardwareH264 encoder(bad); }, "1080 safety guard must reject before driver activation", static_cast<std::int32_t>(E_NOTIMPL));
    }
    {
        auto bad = config; bad.adapterLuid = 0x123456789abcdef0ull;
        rejects([&] { HardwareH264 encoder(bad); }, "missing adapter must not use default hardware/software");
    }
    {
        auto bad = config; bad.transformClsid = L"{00000000-0000-0000-0000-000000000001}";
        rejects([&] { HardwareH264 encoder(bad); }, "unregistered transform must not fall back");
    }
}
}
int main(int argc, char** argv) {
    try {
        policyTests();
        if (argc == 2) hardwareTests(std::stoull(argv[1], nullptr, 16));
        else must(argc == 1, "Usage: hardware-unit-test [explicitAdapterLuidHex]");
        std::printf("PASS checks=%u policySpsAnnexB=1 hardwareLifecycle=%d syntheticOnly=1\n", checks, argc == 2);
        return 0;
    } catch (const std::exception& error) {
        std::fprintf(stderr, "FAIL checks=%u %s\n", checks, error.what()); return 1;
    }
}
