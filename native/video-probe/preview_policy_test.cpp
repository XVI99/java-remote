#include "desktop_source.hpp"
#include "video_pixels.hpp"

#include <array>
#include <cstdio>
#include <initializer_list>

namespace {
using namespace std::string_view_literals;

void require(bool ok, const char *stage) {
    if (!ok) throw std::runtime_error(stage);
}

void arguments() {
    const auto accept = [](std::initializer_list<const char *> args) {
        return probe::parseDesktopArguments(static_cast<int>(args.size()), args.begin());
    };
    const auto production = accept({"desktop", "--bind", "100.64.0.2", "--peer", "100.127.0.1", "--monitor", "18446744073709551615",
        "--device", R"(\\.\DISPLAY2)", "--x", "-2560", "--y", "-100", "--width", "2560", "--height", "1600"});
    const auto loopback = accept({"desktop", "--bind", "127.0.0.1", "--peer", "127.0.0.1", "--loopback-test"});
    require(production && production->monitor && production->monitor->handle == UINTPTR_MAX &&
            production->monitor->x == -2560 && production->monitor->y == -100 &&
            production->monitor->device == R"(\\.\DISPLAY2)" && loopback && !loopback->monitor, "strict argv positive");
    require(!accept({"desktop", "--bind", "127.0.0.1", "--peer", "127.0.0.1"}) &&
            !accept({"desktop", "--bind", "127.0.0.1", "--peer", "127.0.0.2", "--loopback-test"}) &&
            !accept({"desktop", "--bind", "100.64.0.1", "--peer", "100.64.0.2", "--loopback-test"}) &&
            !accept({"desktop", "--bind", "100.64.0.2", "--peer", "100.127.0.1", "--monitor", "0x10",
                "--device", R"(\\.\DISPLAY1)", "--x", "0", "--y", "0", "--width", "1920", "--height", "1080"}) &&
            !accept({"desktop", "--bind", "100.64.0.2", "--peer", "100.127.0.1", "--monitor", "10",
                "--device", "DISPLAY1", "--x", "0", "--y", "0", "--width", "1920", "--height", "1080"}) &&
            !accept({"desktop", "--bind", "100.64.0.2", "--peer", "100.127.0.1", "--monitor", "10",
                "--device", R"(\\.\DISPLAY1)", "--x", "2147483646", "--y", "0", "--width", "1920", "--height", "1080"}),
            "strict argv negative");
    for (const auto fps : {"30", "60", "90", "144"}) {
        const auto f = accept({"desktop", "--bind", "127.0.0.1", "--peer", "127.0.0.1", "--loopback-test",
            "--fps", fps, "--bitrate", "30000000", "--protocol", "2"});
        require(f && f->preset.bitrate == 30'000'000 && f->protocol2, "preset protocol2 parsing");
        const auto physical = accept({"desktop", "--bind", "100.64.0.2", "--peer", "100.127.0.1", "--monitor", "1",
            "--device", R"(\\.\DISPLAY2)", "--x", "-2560", "--y", "0", "--width", "2560", "--height", "1600",
            "--fps", fps, "--bitrate", "2000000"});
        require(physical && physical->preset == probe::DesktopPreset{f->preset.fps,2'000'000}, "production must preserve selected preset");
    }
    for (const auto fps : {"0", "29", "31", "120", "145", "-30", "030"})
        require(!accept({"d", "--bind", "127.0.0.1", "--peer", "127.0.0.1", "--loopback-test",
            "--fps", fps, "--bitrate", "8000000"}), "invalid exact fps rejected");
    for (const auto bps : {"499999", "30000001", "500000000", "-1", "8M", "08000000", "4294967296"})
        require(!accept({"d", "--bind", "127.0.0.1", "--peer", "127.0.0.1", "--loopback-test",
            "--fps", "30", "--bitrate", bps}), "invalid bitrate rejected without clamp");

}

std::string receiveOffer(std::string_view fmtp, std::string_view second = {}) {
    std::string body = "v=0\r\no=- 1 0 IN IP4 127.0.0.1\r\ns=-\r\nt=0 0\r\na=group:BUNDLE d\r\n"
                       "m=video 9 UDP/TLS/RTP/SAVPF 101";
    if (!second.empty()) body += " 102";
    body += "\r\nc=IN IP4 0.0.0.0\r\na=mid:d\r\na=recvonly\r\na=rtcp-mux\r\na=setup:actpass\r\n"
            "a=ice-ufrag:test\r\na=ice-pwd:abcdefghijklmnopqrstuvwxyz\r\n"
            "a=fingerprint:sha-256 00:00:00:00:00:00:00:00:00:00:00:00:00:00:00:00:"
            "00:00:00:00:00:00:00:00:00:00:00:00:00:00:00:00\r\n"
            "a=rtpmap:101 H264/90000\r\na=fmtp:101 ";
    body.append(fmtp);
    body += "\r\n";
    if (!second.empty()) body += "a=rtpmap:102 H264/90000\r\na=fmtp:102 " + std::string(second) + "\r\n";
    return body;
}

void offerPolicy() {
    constexpr auto level31 = "profile-level-id=42e01f;packetization-mode=1;level-asymmetry-allowed=1"sv;
    constexpr auto level40 = "profile-level-id=42e028;packetization-mode=1;level-asymmetry-allowed=0"sv;
    const auto sanitize = [](const std::string &sdp, probe::SourceSize size = {2560, 1440}) {
        return probe::sanitizeOffer(sdp, "100.65.3.5", size);
    };
    const auto full = sanitize(receiveOffer(level31, level40));
    require(full.pt == 102 && full.level == 40 && full.format == probe::VideoFormat{1920, 1080, 30, 8'000'000} &&
            full.fmtp.find("42e028") != std::string::npos, "1080 and prefer best compatible PT");
    const auto lower = sanitize(receiveOffer(level31));
    require(lower.pt == 101 && lower.level == 31 && lower.format == probe::VideoFormat{1280, 720, 30, 8'000'000},
            "asymmetry is not permission to exceed receive level");
    require(sanitize(receiveOffer("packetization-mode=1")).format == lower.format, "RFC default level");
    require(sanitize(receiveOffer(std::string(level40) + ";max-fs=3600")).format == lower.format &&
            sanitize(receiveOffer(std::string(level40) + ";max-mbps=108000")).format == lower.format &&
            sanitize(receiveOffer(std::string(level31) + ";max-fs=8192;max-mbps=245760")).format == lower.format,
            "admit only compatible macroblock envelopes");
    require(sanitize(receiveOffer(level40), {2560, 1600}).format.width == 1728 &&
            sanitize(receiveOffer(level40), {2560, 1600}).format.height == 1080 &&
            sanitize(receiveOffer(level31), {2560, 1600}).format.width == 1152 &&
            sanitize(receiveOffer(level40), {1366, 767}).format == probe::VideoFormat{1364, 766, 30, 8'000'000},
            "full non-16:9 source, nearest even pixels, never upscale");
    for (const auto fmtp : {"profile-level-id=42e016;packetization-mode=1"sv,
                           "profile-level-id=42e01e;packetization-mode=1"sv,
                           "profile-level-id=640c28;packetization-mode=1"sv,
                           "profile-level-id=42e028;packetization-mode=0"sv,
                           "profile-level-id=42e028;packetization-mode=1;max-br=7000"sv,
                           "profile-level-id=42e028;packetization-mode=1;max-fs=abc"sv}) {
        bool rejected = false;
        try { sanitize(receiveOffer(fmtp)); } catch (const probe::InvalidOffer &) { rejected = true; }
        catch (const probe::UnsupportedPreset &) { rejected = true; }
        require(rejected, "reject incompatible receive cap/profile/mode");
    }
    const auto select = [&](unsigned fps, unsigned bitrate, std::string_view params) {
        return probe::sanitizeOffer(receiveOffer(params), "100.65.3.5", probe::SourceSize{1920,1080}, {fps,bitrate});
    };
    constexpr auto l42 = "profile-level-id=42e02a;packetization-mode=1";
    for (const auto rate : {2'000'000u, 8'000'000u, 30'000'000u}) {
        const auto s = select(30,rate,l42);
        require(s.format.bitrate == rate && s.format.fps == 30 && s.format.width == 1920 &&
                probe::fitsLevel(s.format,s.level), "2/8/30 exact negotiated bitrate");
        if (rate == 30'000'000) require(s.level == 41, "1080p30 at30M requires4.1 not4.0");
    }
    require(select(60,8'000'000,l42).format == probe::VideoFormat{1920,1080,60,8'000'000}, "1080p60 level4.2");
    for (const auto fps : {90u,144u}) {
        const auto s = select(fps,8'000'000,l42);
        require(s.format == probe::VideoFormat{1280,720,fps,8'000'000} && s.level == 42,
                "highfps whole-source fit to720 within4.2");
        require(!probe::fitsLevel({1920,1080,fps,8'000'000},42), "1080p90/144 cannot fit4.2");
    }
    require(select(60,8'000'000,"profile-level-id=42e020;packetization-mode=1").level == 32,
            "720p60 needs3.2");
    for (const auto params : {"profile-level-id=42e01f;packetization-mode=1",
            "profile-level-id=42e02a;packetization-mode=1;max-br=29999",
            "profile-level-id=42e02a;packetization-mode=1;max-fs=100",
            "profile-level-id=42e02a;packetization-mode=1;max-mbps=100"}) {
        bool rejected = false;
        try { select(30,30'000'000,params); } catch (const probe::UnsupportedPreset &) { rejected = true; }
        require(rejected, "30M receiver caps cannot be bypassed by reducing resolution");
    }
    const auto exact = select(30,30'000'000,"profile-level-id=42e02a;packetization-mode=1;max-br=30000");
    require(exact.maxBitrate == 30'000'000 && exact.level <= 42, "explicit decimal kbit/s boundary");
    require(probe::frameTime(144,144,10'000'000) == 10'000'000 &&
            probe::frameTime(2,144,90'000) - probe::frameTime(1,144,90'000) == 625, "rational frame times");

    const auto hwTrial = probe::sanitizeOffer(receiveOffer(l42),"100.65.3.5",probe::SourceSize{1920,1080},{60,8'000'000},true);
    require(hwTrial.format==probe::VideoFormat{1280,720,60,8'000'000}&&hwTrial.level==32,
            "physical highFPS negotiation stays in verified720 hardware envelope");
    require(probe::sourceAllowsFps({144000,1000},144)&&probe::sourceAllowsFps({60000,1000},60)&&
            !probe::sourceAllowsFps({60000,1001},60)&&!probe::sourceAllowsFps({144,0},144)&&
            !probe::sourceAllowsFps({120,1},144),"physical refresh rational is not DPI or a guessed nominalFPS");

}

void pixels() {
    std::array<std::uint32_t, 8 * 10> padded{};
    for (unsigned y = 0; y < 8; ++y)
        for (unsigned x = 0; x < 8; ++x)
            padded[y * 10 + x] = y < 4 ? (x < 4 ? 0u : 0x00ffffffu) : (x < 4 ? 0x00ff0000u : 0x000000ffu);
    const probe::Nv12Scaler scaler({8, 8}, {4, 4, 30, 8'000'000});
    std::array<std::uint8_t, 24> result{};
    scaler.convert(padded, 10, result);
    require(result[0] == 16 && result[3] == 235 && result[12] == 63 && result[15] == 32 &&
            result[16] == 128 && result[17] == 128 && result[21] == 240 && result[22] == 240,
            "full scaled BGRA/NV12 image, stride and BT.709 range");
    probe::PointerShape cursor;
    std::array<std::uint32_t, 4> patch{0x00a0a0a0u, 0x00445566u, 0x008899aau, 0x00bbbbccu};
    constexpr std::array<std::uint8_t, 8> color{0xff, 0, 0, 0x80, 1, 2, 3, 255};
    require(cursor.set(probe::PointerKind::Color, 2, 1, 8, color), "color pointer parse");
    cursor.blend(patch, {2, 2}, 0, 0);
    require(patch[0] == 0x005050d0u && patch[1] == 0x00030201u, "pointer alpha");
    constexpr std::array<std::uint8_t, 2> mono{0x80, 0xc0};
    require(cursor.set(probe::PointerKind::Mono, 2, 2, 1, mono), "mono pointer parse");
    cursor.blend(patch, {2, 2}, -1, 1);
    require(patch[2] == 0x00ffffffu, "pointer monochrome clip AND/XOR");
    constexpr std::array<std::uint8_t, 8> masked{0xff, 0, 0, 255, 1, 2, 3, 0};
    require(cursor.set(probe::PointerKind::MaskedColor, 2, 1, 8, masked), "masked color pointer parse");
    cursor.blend(patch, {2, 2}, 0, 1);
    require(patch[2] == 0x00ffff00u && patch[3] == 0x00030201u, "pointer color XOR/replacement");
    require(!cursor.set(probe::PointerKind::Mono, 2, 5, 1, mono), "malformed shape cleared");
}
} // namespace

int main() {
    try {
        arguments();
        offerPolicy();
        pixels();
        std::puts("desktop argv, 1080/720 RFC level/geometry policy, BT.709 scaling and cursor composition passed; no desktop or network");
        return 0;
    } catch (const std::exception &error) {
        std::fprintf(stderr, "desktop policy test: %s\n", error.what());
        return 1;
    }
}
