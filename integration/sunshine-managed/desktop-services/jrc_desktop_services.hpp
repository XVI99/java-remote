#pragma once

#include <algorithm>
#include <charconv>
#include <cstdint>
#include <limits>
#include <string>
#include <string_view>
#include <vector>
#include <cctype>
#include <nlohmann/json.hpp>
#ifdef _WIN32
#ifndef NOMINMAX
#define NOMINMAX
#endif
#include <windows.h>
#ifndef JRC_DESKTOP_TEXT_ONLY
#include "config.h"
#include "jrc_display_target.hpp"
#include "platform/windows/jrc_canvas.h"
#endif
#endif

namespace jrc::desktop_services {
  using json = nlohmann::json;

  inline bool number(std::string_view text, std::uint64_t &value) {
    const auto result = std::from_chars(text.data(),text.data() + text.size(),value);
    return !text.empty() && result.ec == std::errc{} && result.ptr == text.data() + text.size();
  }

  inline std::string hex(const unsigned char *bytes, std::size_t length) {
    constexpr char digits[] = "0123456789abcdef";
    std::string result(length * 2,'0');
    for (std::size_t i = 0; i < length; ++i) {
      result[2 * i] = digits[bytes[i] >> 4];
      result[2 * i + 1] = digits[bytes[i] & 15];
    }
    return result;
  }

  // Bounded transport chunks, with no application character-count ceiling.
  inline json text_range(const unsigned char *text, std::size_t bytes, std::uint64_t revision,
                         std::uint64_t expected, std::uint64_t offset) {
    if ((expected && revision != expected) || offset > bytes || offset % 2) {
      return {{"ok",false},{"reason","changed"}};
    }
    const auto count = std::min<std::size_t>(32768,bytes - static_cast<std::size_t>(offset));
    return {{"ok",true},{"revision",std::to_string(revision)},{"bytes",std::to_string(bytes)},
            {"offset",std::to_string(offset)},{"encoding","utf-16le"},
            {"data",hex(text + offset,count)}};
  }

#ifdef _WIN32
  inline std::string utf8(std::wstring_view text) {
    if (text.empty()) return {};
    const int length = WideCharToMultiByte(CP_UTF8,WC_ERR_INVALID_CHARS,text.data(),int(text.size()),nullptr,0,nullptr,nullptr);
    if (length <= 0) return {};
    std::string result(length,'\0');
    WideCharToMultiByte(CP_UTF8,WC_ERR_INVALID_CHARS,text.data(),int(text.size()),result.data(),length,nullptr,nullptr);
    return result;
  }

#ifndef JRC_DESKTOP_TEXT_ONLY
  inline json displays() {
    json result = json::array();
    std::vector<jrc::canvas_tile_t> tiles;
    if (jrc::uses_canvas_view(config::sunshine.jrc_managed_mode,config::video.output_name)) {
      const auto layout=jrc::resolve_canvas_layout();if(!layout)return result;tiles=layout->tiles;
    }
    UINT32 path_count=0,mode_count=0;
    if(GetDisplayConfigBufferSizes(QDC_ONLY_ACTIVE_PATHS,&path_count,&mode_count)!=ERROR_SUCCESS||path_count>128||mode_count>256)return result;
    std::vector<DISPLAYCONFIG_PATH_INFO> paths(path_count);std::vector<DISPLAYCONFIG_MODE_INFO> modes(mode_count);
    if(QueryDisplayConfig(QDC_ONLY_ACTIVE_PATHS,&path_count,paths.data(),&mode_count,modes.data(),nullptr)!=ERROR_SUCCESS||path_count>paths.size()||mode_count>modes.size())return result;
    for(UINT32 i=0;i<path_count;++i){
      const auto& path=paths[i];DISPLAYCONFIG_SOURCE_DEVICE_NAME source{};
      source.header={DISPLAYCONFIG_DEVICE_INFO_GET_SOURCE_NAME,sizeof(source),path.sourceInfo.adapterId,path.sourceInfo.id};
      DISPLAYCONFIG_TARGET_DEVICE_NAME target{};
      target.header={DISPLAYCONFIG_DEVICE_INFO_GET_TARGET_NAME,sizeof(target),path.targetInfo.adapterId,path.targetInfo.id};
      if(DisplayConfigGetDeviceInfo(&source.header)!=ERROR_SUCCESS||DisplayConfigGetDeviceInfo(&target.header)!=ERROR_SUCCESS)continue;
      RECT rect{};bool selected=false;
      for(const auto& tile:tiles)if(tile.name==source.viewGdiDeviceName){rect=tile.bounds;selected=true;break;}
      if(tiles.empty()&&jrc::has_display_target(config::sunshine.jrc_managed_mode,config::video.output_name)){
        const auto pathText=utf8(target.monitorDevicePath);
        const auto identity=hex(reinterpret_cast<const unsigned char*>(pathText.data()),pathText.size());
        // Profile identities are UTF-8 hex, matching the exact active CCD target.
        auto expected=std::string_view(config::video.output_name).substr(jrc::display_target_prefix.size());
        std::string lower(expected);std::transform(lower.begin(),lower.end(),lower.begin(),[](unsigned char c){return char(std::tolower(c));});
        if(identity==lower&&path.sourceInfo.modeInfoIdx<mode_count){
          const auto& mode=modes[path.sourceInfo.modeInfoIdx];
          if(mode.infoType==DISPLAYCONFIG_MODE_INFO_TYPE_SOURCE){const auto& s=mode.sourceMode;rect={s.position.x,s.position.y,s.position.x+LONG(s.width),s.position.y+LONG(s.height)};selected=true;}
        }
      }
      if(!selected)continue;
      const std::wstring name=target.monitorFriendlyDeviceName[0]?target.monitorFriendlyDeviceName:source.viewGdiDeviceName;
      result.push_back({{"id",utf8(source.viewGdiDeviceName)},{"name",utf8(name)},
                        {"x",rect.left},{"y",rect.top},{"width",rect.right-rect.left},{"height",rect.bottom-rect.top}});
    }
    return result;
  }
#endif

  inline json clipboard(std::uint64_t expected, std::uint64_t offset) {
    static_assert(sizeof(wchar_t) == 2);
    if (!OpenClipboard(nullptr)) return {{"ok",false},{"reason","busy"}};
    struct Close { ~Close() { CloseClipboard(); } } close;
    const auto revision = GetClipboardSequenceNumber();
    if (!IsClipboardFormatAvailable(CF_UNICODETEXT)) {
      return {{"ok",true},{"revision",std::to_string(revision)},{"bytes","0"},{"data",""},{"encoding","utf-16le"},{"offset","0"},{"hasText",false}};
    }
    const auto handle = GetClipboardData(CF_UNICODETEXT);
    if (!handle) return {{"ok",false},{"reason","unavailable"}};
    const auto capacity = GlobalSize(handle);
    const auto *text = static_cast<const wchar_t*>(GlobalLock(handle));
    if (!text) return {{"ok",false},{"reason","unavailable"}};
    struct Unlock { HGLOBAL handle; ~Unlock() { GlobalUnlock(handle); } } unlock{handle};
    static DWORD previous = 0;
    static std::size_t length = 0;
    if (previous != revision || length >= capacity / sizeof(wchar_t)) {
      length = 0;
      const auto limit = capacity / sizeof(wchar_t);
      while (length < limit && text[length]) ++length;
      previous = revision;
    }
    auto result = text_range(reinterpret_cast<const unsigned char*>(text),length * sizeof(wchar_t),revision,expected,offset);
    if (result.value("ok",false)) result["hasText"] = true;
    return result;
  }
#else
  inline json displays() { return json::array(); }
  inline json clipboard(std::uint64_t,std::uint64_t) { return {{"ok",false},{"reason","unsupported"}}; }
#endif
}
