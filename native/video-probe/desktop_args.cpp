#include "desktop_source.hpp"

#include <array>
#include <charconv>
#include <limits>

namespace probe {
namespace {
using View = std::string_view;

template<class T> std::optional<T> decimal(View text) {
    if (text.empty() || text.size() > 20) return std::nullopt;
    const auto digits = text.front() == '-' ? text.substr(1) : text;
    if (digits.empty() || (digits.front() == '0' && text != "0")) return std::nullopt;
    T number{};
    const auto end = text.data() + text.size();
    const auto result = std::from_chars(text.data(), end, number);
    return result.ec == std::errc{} && result.ptr == end ? std::optional<T>{number} : std::nullopt;
}

bool gdiName(View name) {
    constexpr View prefix = R"(\\.\DISPLAY)";
    if (!name.starts_with(prefix) || name.size() >= 32) return false;
    name.remove_prefix(prefix.size());
    return decimal<unsigned>(name).value_or(0) != 0;
}
} // namespace

std::optional<DesktopOptions> parseDesktopArguments(int argc, const char *const *argv) {
    bool v2 = false;
    if (argc >= 3 && View(argv[argc - 2]) == "--protocol" && View(argv[argc - 1]) == "2") {
        v2 = true;
        argc -= 2;
    }
    const bool hasPreset = argc == 10 || argc == 21;
    const int base = argc - (hasPreset ? 4 : 0);
    DesktopPreset preset;
    if (hasPreset) {
        if (View(argv[base]) != "--fps" || View(argv[base + 2]) != "--bitrate") return std::nullopt;
        preset = {decimal<unsigned>(argv[base + 1]).value_or(0), decimal<unsigned>(argv[base + 3]).value_or(0)};
        if (!validDesktopPreset(preset)) return std::nullopt;
    }
    // Loopback requires the literal opt-in and never accepts any monitor fields.
    if (base == 6) {
        const auto local = parseArguments(base, argv);
        if (local && validEndpoints(local->bind, local->peer, true)) return DesktopOptions{*local, std::nullopt, preset, v2};
        return std::nullopt;
    }
    if (base != 17) return std::nullopt;
    constexpr std::array<View, 8> flags{"--bind", "--peer", "--monitor", "--device", "--x", "--y", "--width", "--height"};
    for (std::size_t i = 0; i < flags.size(); ++i)
        if (View(argv[i * 2 + 1]) != flags[i]) return std::nullopt;
    if (!validEndpoints(argv[2], argv[4], false) || !gdiName(argv[8])) return std::nullopt;
    const auto handle = decimal<std::uintptr_t>(argv[6]);
    const auto x = decimal<std::int32_t>(argv[10]), y = decimal<std::int32_t>(argv[12]);
    const auto w = decimal<unsigned>(argv[14]), h = decimal<unsigned>(argv[16]);
    if (!handle || !*handle || !x || !y || !w || *w < 2 || *w > 16384 || !h || *h < 2 || *h > 16384 ||
        std::uint64_t(*w) * *h > 33'554'432 || std::int64_t(*x) + *w > std::numeric_limits<std::int32_t>::max() ||
        std::int64_t(*y) + *h > std::numeric_limits<std::int32_t>::max()) return std::nullopt;
    return DesktopOptions{{argv[2], argv[4]}, MonitorSpec{*handle, argv[8], *x, *y, {*w, *h}}, preset, v2};
}

} // namespace probe
