#pragma once

// The same allowlist and binary framing are compiled into both Windows peers.
// No clipboard format name, path, shell object, or handle comes from the wire.
#ifndef NOMINMAX
#define NOMINMAX
#endif
#include <windows.h>
#include <algorithm>
#include <array>
#include <cstdint>
#include <cstring>
#include <charconv>
#include <string_view>
#include <limits>
#include <vector>

namespace jrc::clip {
  using bytes = std::vector<unsigned char>;
  constexpr std::size_t chunk_size = 96 * 1024;
  enum class kind : unsigned char { text = 1, html, rtf, png, dib5, dib };
  enum class status { ok, busy, changed, omitted, invalid, memory };

  inline UINT native(kind type) {
    switch (type) {
      case kind::text: return CF_UNICODETEXT;
      case kind::html: return RegisterClipboardFormatW(L"HTML Format");
      case kind::rtf: return RegisterClipboardFormatW(L"Rich Text Format");
      case kind::png: return RegisterClipboardFormatW(L"PNG");
      case kind::dib5: return CF_DIBV5;
      case kind::dib: return CF_DIB;
      default: return 0;
    }
  }

  inline UINT origin() { return RegisterClipboardFormatW(L"giantsRemote.Clipboard.v2"); }

  // Reject malformed lengths and never transmit allocator padding. DIB profiles
  // may name external files; only self-contained pixel data is exchanged.
  inline std::uint32_t big32(const unsigned char *p) {
    return (std::uint32_t(p[0]) << 24) | (std::uint32_t(p[1]) << 16) |
           (std::uint32_t(p[2]) << 8) | p[3];
  }

  inline std::uint32_t png_crc(const unsigned char *p, std::size_t n) {
    static const auto table = [] {
      std::array<std::uint32_t,256> t {};
      for (unsigned i=0;i<256;++i) {
        auto v = i;
        for (int bit=0;bit<8;++bit) v = (v>>1) ^ ((v&1u) ? 0xedb88320u : 0u);
        t[i] = v;
      }
      return t;
    }();
    auto crc = 0xffffffffu;
    for (std::size_t i=0;i<n;++i) crc = table[(crc ^ p[i]) & 255u] ^ (crc>>8);
    return ~crc;
  }

  inline std::size_t image_size(kind type, const unsigned char *p, std::size_t n) {
    if (type == kind::png) {
      static constexpr unsigned char signature[] = {137,80,78,71,13,10,26,10};
      if (n < 45 || std::memcmp(p,signature,8) || big32(p+8) != 13 || std::memcmp(p+12,"IHDR",4)) return 0;
      const auto width = big32(p+16), height = big32(p+20);
      if (!width || !height || std::uint64_t(width) * height > 134217728) return 0;
      bool pixels = false;
      for (std::size_t offset = 8; n - offset >= 12;) {
        const auto count = big32(p+offset);
        if (count > n-offset-12 || count > 0x7fffffffu ||
            png_crc(p+offset+4,count+4) != big32(p+offset+8+count)) return 0;
        if (!std::memcmp(p+offset+4,"IDAT",4) && count) pixels = true;
        if (!std::memcmp(p+offset+4,"IEND",4)) return !count && pixels ? offset+12 : 0;
        offset += std::size_t(12) + count;
      }
      return 0;
    }
    BITMAPINFOHEADER header {};
    if (n < sizeof(header)) return 0;
    std::memcpy(&header,p,sizeof(header));
    const auto size = header.biSize;
    if ((size != 40 && size != 108 && size != 124) || size > n || (type == kind::dib5 && size != 124) ||
        header.biWidth <= 0 || header.biHeight == 0 || header.biPlanes != 1) return 0;
    if (size == 124) {
      BITMAPV5HEADER v5 {};
      std::memcpy(&v5,p,sizeof(v5));
      if (v5.bV5ProfileData || v5.bV5ProfileSize || v5.bV5CSType == 0x4c494e4bu ||
          v5.bV5CSType == 0x4d424544u) return 0;
    }
    const auto bpp = header.biBitCount;
    if (bpp != 1 && bpp != 4 && bpp != 8 && bpp != 16 && bpp != 24 && bpp != 32) return 0;
    const bool masks = header.biCompression == BI_BITFIELDS;
    if (header.biCompression != BI_RGB && !(masks && (bpp == 16 || bpp == 32))) return 0;
    const auto width = std::uint64_t(header.biWidth);
    const auto height = std::uint64_t(header.biHeight < 0 ? -std::int64_t(header.biHeight) : header.biHeight);
    if (width*height > 134217728) return 0;
    const auto stride = ((width * bpp + 31) / 32) * 4;
    const auto colors = header.biClrUsed ? header.biClrUsed : (bpp <= 8 ? (1u << bpp) : 0u);
    if (colors > 65536 || (bpp <= 8 && colors > (1u << bpp))) return 0;
    const auto pixels = stride * height;
    if (header.biSizeImage && header.biSizeImage != pixels) return 0;
    const auto used = size + (masks && size == 40 ? 12 : 0) + colors * 4 + pixels;
    return used <= n ? std::size_t(used) : 0;
  }

  // CF_HTML offsets are UTF-8 byte positions, not character indices.
  inline std::size_t html_size(const unsigned char *p, std::size_t n) {
    const std::string_view str(reinterpret_cast<const char *>(p),n);
    const auto header = str.substr(0,std::min<std::size_t>(n,4096));
    auto field = [&](std::string_view key) -> std::int64_t {
      auto index = header.find(key);
      if (index == std::string_view::npos) return -2;
      index += key.size();
      while (index < header.size() && (header[index]==' ' || header[index]=='\t')) ++index;
      std::int64_t value = -1;
      auto end = header.data()+header.size();
      const auto r = std::from_chars(header.data()+index,end,value);
      if (r.ec != std::errc{} || r.ptr==end || (*r.ptr!='\r' && *r.ptr!='\n')) return -2;
      return value;
    };
    const auto start = field("StartHTML:"), stop = field("EndHTML:");
    if (start < -1 || stop < -1) return 0;
    auto count = stop < 0 ? str.find('\0') : std::size_t(stop);
    if (!count || count > n || (start >= 0 && std::size_t(start) >= count) ||
        std::memchr(p,0,count)) return 0;
    const auto first = field("StartFragment:"), last = field("EndFragment:");
    if (first != -2 || last != -2) {
      if (first < 0 || first < start || last < first || std::uint64_t(last) > count) return 0;
    }
    return count;
  }

  // Skip escaped braces and binary fields. A NUL inside \binN is data.
  inline std::size_t rtf_size(const unsigned char *p, std::size_t n) {
    if (n < 6 || std::memcmp(p,"{\\rtf",5)) return 0;
    std::size_t depth = 0;
    for (std::size_t i=0; i<n;) {
      const auto c = p[i++];
      if (!c) return 0;
      if (c=='{') { ++depth; continue; }
      if (c=='}') { if (!--depth) return i; continue; }
      if (c!='\\') continue;
      if (i >= n) return 0;
      if (n-i>=4 && !std::memcmp(p+i,"bin",3) && p[i+3]>='0' && p[i+3]<='9') {
        std::size_t length = 0;
        auto begin = reinterpret_cast<const char*>(p);
        const auto r = std::from_chars(begin+i+3,begin+n,length);
        if (r.ec!=std::errc{}) return 0;
        i = std::size_t(r.ptr-begin);
        if (i<n && p[i]==' ') ++i;
        if (length > n-i) return 0;
        i += length;
      } else ++i;
    }
    return 0;
  }

  inline std::size_t rich_size(kind type,const unsigned char *p,std::size_t n) {
    const auto length = type == kind::html ? html_size(p,n) : rtf_size(p,n);
    if (!length) return 0;
    std::size_t end = length;
    while (end<n && end-length<2 && (p[end]=='\r' || p[end]=='\n')) ++end;
    return end;
  }

  inline std::size_t used(kind type, const unsigned char *p, std::size_t n) {
    if (!n) return 0;
    if (type == kind::text) {
      for (std::size_t i=0; i+1<n; i+=2) if (!(p[i] | p[i+1])) return i+2;
      return 0;
    }
    if (type == kind::html || type == kind::rtf) {
      auto end = rich_size(type,p,n);
      return end && end < n && !p[end] ? end+1 : 0;
    }
    return image_size(type,p,n);
  }

  inline bool room(std::uint64_t extra) {
    MEMORYSTATUSEX memory {};
    memory.dwLength = sizeof(memory);
    return GlobalMemoryStatusEx(&memory) && extra < memory.ullAvailVirtual / 2 &&
           extra < memory.ullAvailPageFile / 2;
  }

  // Format identifier, uint64 little-endian byte count, native bytes. No
  // fixed text length, including when plain and rich representations coexist.
  inline void append(bytes &out, kind type, const unsigned char *p, std::size_t n) {
    out.push_back(static_cast<unsigned char>(type));
    for (unsigned i=0; i<8; ++i) out.push_back(static_cast<unsigned char>(std::uint64_t(n) >> (8*i)));
    out.insert(out.end(),p,p+n);
  }

  template<class Consume>
  bool unpack(const bytes &data, Consume consume) {
    unsigned seen = 0;
    std::size_t pos = 0;
    while (pos < data.size()) {
      if (data.size()-pos < 9) return false;
      const auto id = data[pos++];
      if (!id || id > unsigned(kind::dib) || (seen & (1u << id))) return false;
      seen |= 1u << id;
      std::uint64_t n = 0;
      for (unsigned i=0; i<8; ++i) n |= std::uint64_t(data[pos++]) << (8*i);
      if (!n || n > data.size()-pos || used(kind(id),data.data()+pos,std::size_t(n)) != n ||
          !consume(kind(id),data.data()+pos,std::size_t(n))) return false;
      pos += std::size_t(n);
    }
    return seen != 0;
  }

  struct lock {
    explicit lock(HWND window = nullptr): opened(OpenClipboard(window) != FALSE) {}
    ~lock() { if (opened) CloseClipboard(); }
    bool opened;
  };

  // Must be called with the clipboard open, including for older text clients.
  inline bool excluded() {
    if (IsClipboardFormatAvailable(CF_HDROP) || IsClipboardFormatAvailable(origin()) ||
        IsClipboardFormatAvailable(RegisterClipboardFormatW(L"FileGroupDescriptorW")) ||
        IsClipboardFormatAvailable(RegisterClipboardFormatW(L"ExcludeClipboardContentFromMonitorProcessing")))
      return true;
    for (auto name : {L"CanIncludeInClipboardHistory",L"CanUploadToCloudClipboard"}) {
      const auto id = RegisterClipboardFormatW(name);
      if (!id || !IsClipboardFormatAvailable(id)) continue;
      const auto flag = GetClipboardData(id);
      if (!flag || GlobalSize(flag)<sizeof(DWORD)) return true;
      const auto value = static_cast<const DWORD *>(GlobalLock(flag));
      if (!value) return true;
      const bool excluded = !*value;
      GlobalUnlock(flag);
      if (excluded) return true;
    }
    return false;
  }

  inline status read(DWORD expected, bytes &out) {
    out.clear();
    lock clipboard;
    if (!clipboard.opened) return status::busy;
    if (GetClipboardSequenceNumber() != expected) return status::changed;
    if (excluded()) return status::omitted;
    bool bitmap = false;
    // Preserve all useful alternatives; prioritize rich formats for programs
    // that enumerate the clipboard rather than asking for one specific type.
    for (auto type : {kind::html,kind::rtf,kind::text,kind::png,kind::dib5,kind::dib}) {
      if (type == kind::dib && bitmap) continue;
      const auto id = native(type);
      if (!id || !IsClipboardFormatAvailable(id)) continue;
      const auto memory = GetClipboardData(id);
      if (!memory) continue;
      const auto n = GlobalSize(memory);
      auto p = static_cast<const unsigned char *>(GlobalLock(memory));
      if (!p) continue;
      struct unlock { HGLOBAL value; ~unlock(){ GlobalUnlock(value); } } release {memory};
      const bool rich = type == kind::html || type == kind::rtf;
      const auto length = rich ? rich_size(type,p,n) : used(type,p,n);
      if (!length) continue;
      if (rich) {
        if (!room(length+1)) return status::memory;
        out.push_back(static_cast<unsigned char>(type));
        for (unsigned i=0; i<8; ++i) out.push_back(static_cast<unsigned char>(std::uint64_t(length+1) >> (8*i)));
        out.insert(out.end(),p,p+length);
        out.push_back(0);
      } else {
        if (!room(length)) return status::memory;
        append(out,type,p,length);
        if (type == kind::dib5) bitmap = true;
      }
    }
    if (GetClipboardSequenceNumber() != expected) return status::changed;
    return out.empty() ? status::omitted : status::ok;
  }

  // Validate and allocate EVERY representation before EmptyClipboard. A
  // malformed, incomplete or stale upload must never clear an existing copy.
  template<class Granted>
  status publish(const bytes &data, DWORD expected, DWORD &actual, Granted granted) {
    struct item {
      UINT id {};
      HGLOBAL memory {};
      ~item() { if (memory) GlobalFree(memory); }
    };
    std::array<item,7> table {};
    std::size_t count = 0;
    if (!room(data.size())) return status::memory;
    const auto prepare = [&](UINT id, const unsigned char *p, std::size_t n) {
      auto &entry = table[count++];
      entry.id = id;
      entry.memory = GlobalAlloc(GMEM_MOVEABLE | GMEM_ZEROINIT,n);
      if (!id || !entry.memory) return false;
      auto dst = GlobalLock(entry.memory);
      if (!dst) return false;
      std::memcpy(dst,p,n);
      GlobalUnlock(entry.memory);
      return true;
    };
    const unsigned char marker = 1;
    // Publish provenance first. Even if a subsequent OS write fails, no
    // partial clipboard can be mistaken for a fresh local copy.
    if (!prepare(origin(),&marker,1)) return status::memory;
    if (!unpack(data,[&](kind type,const unsigned char *p,std::size_t n) { return prepare(native(type),p,n); }))
      return status::invalid;
    struct owner {
      HWND window = CreateWindowExW(0,L"STATIC",L"",0,0,0,0,0,HWND_MESSAGE,nullptr,GetModuleHandleW(nullptr),nullptr);
      ~owner() { if (window) DestroyWindow(window); }
    } host;
    if (!host.window) return status::busy;
    lock clipboard(host.window);
    if (!clipboard.opened) return status::busy;
    if (GetClipboardSequenceNumber() != expected || !granted()) return status::changed;
    if (!EmptyClipboard()) return status::busy;
    bool complete = true;
    for (std::size_t i=0;i<count;++i) {
      auto &entry = table[i];
      if (SetClipboardData(entry.id,entry.memory)) entry.memory = nullptr;
      else if (!i) return status::memory;
      else complete = false;
    }
    actual = GetClipboardSequenceNumber();
    return complete ? status::ok : status::memory;
  }
}
