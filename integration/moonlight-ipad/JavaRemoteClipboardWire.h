#pragma once

// The Windows service accepts only these representations. Never copy a native
// object, filename, provider identifier or unvalidated length from the wire.
#include <stdbool.h>
#include <stdint.h>
#include <stddef.h>
#include <string.h>
#include "JavaRemoteTransferPacing.h"

enum {
    JRClipText = 1, JRClipHTML, JRClipRTF, JRClipPNG, JRClipDIB5, JRClipDIB,
    JRClipKinds
};

typedef struct {
    const uint8_t *bytes;
    size_t size;
} JRClipPart;

typedef enum { JRClipIdle, JRClipSend, JRClipReceive, JRClipConflict } JRClipDecision;

static inline JRClipDecision JRClipDecide(bool local, bool remote) {
    if (local && remote) return JRClipConflict;
    return local ? JRClipSend : remote ? JRClipReceive : JRClipIdle;
}

static inline uint16_t JRClipLE16(const uint8_t *p) {
    return (uint16_t)(p[0] | (uint16_t)p[1] << 8);
}

static inline uint32_t JRClipLE32(const uint8_t *p) {
    return JRClipLE16(p) | (uint32_t)JRClipLE16(p + 2) << 16;
}

static inline uint32_t JRClipBE32(const uint8_t *p) {
    return (uint32_t)p[0] << 24 | (uint32_t)p[1] << 16 | (uint32_t)p[2] << 8 | p[3];
}

static inline void JRClipPutLE(uint8_t *p, uint64_t n, unsigned count) {
    for (unsigned i = 0; i < count; i++) p[i] = (uint8_t)(n >> (8 * i));
}

static inline int JRClipNibble(uint8_t c) {
    if (c >= '0' && c <= '9') return c - '0';
    if (c >= 'a' && c <= 'f') return c - 'a' + 10;
    return -1;
}

static inline bool JRClipDecodeChunk(const uint8_t *hex, size_t n, uint8_t *out, size_t remaining) {
    size_t bytes = remaining < JRClipChunk ? remaining : JRClipChunk;
    if (!bytes || n != 2 * bytes) return false;
    for (size_t i = 0; i < bytes; i++) {
        int hi = JRClipNibble(hex[2*i]), lo = JRClipNibble(hex[2*i + 1]);
        if (hi < 0 || lo < 0) return false;
        out[i] = (uint8_t)((hi << 4) | lo);
    }
    return true;
}

static inline void JRClipEncodeChunk(const uint8_t *p, size_t n, uint8_t *hex) {
    static const char digits[] = "0123456789abcdef";
    for (size_t i = 0; i < n; i++) {
        hex[2*i] = digits[p[i] >> 4];
        hex[2*i+1] = digits[p[i] & 15];
    }
}

static inline bool JRClipTextValid(const uint8_t *p, size_t n) {
    if (n < 2 || n % 2 || JRClipLE16(p + n - 2)) return false;
    for (size_t i = 0; i < n - 2; i += 2) {
        uint16_t unit = JRClipLE16(p + i);
        if (!unit || (unit >= 0xdc00 && unit <= 0xdfff)) return false;
        if (unit >= 0xd800 && unit <= 0xdbff) {
            i += 2;
            unit = JRClipLE16(p + i);
            if (unit < 0xdc00 || unit > 0xdfff) return false;
        }
    }
    return true;
}

static inline bool JRClipDecimal(const uint8_t *p, size_t n, size_t *i, size_t *out) {
    size_t start = *i, value = 0;
    while (*i < n && p[*i] >= '0' && p[*i] <= '9') {
        unsigned digit = p[(*i)++] - '0';
        if (value > (SIZE_MAX - digit) / 10) return false;
        value = value * 10 + digit;
    }
    *out = value;
    return *i > start;
}

static inline bool JRClipRichEnd(const uint8_t *p, size_t n, size_t end) {
    for (int i = 0; i < 2 && end < n && (p[end] == '\r' || p[end] == '\n'); i++) end++;
    return end == n - 1 && !p[end];
}

// Validate the RTF envelope without rendering it or resolving embedded objects.
static inline bool JRClipRTFValid(const uint8_t *p, size_t n) {
    if (n < 7 || memcmp(p, "{\\rtf", 5)) return false;
    size_t depth = 0;
    for (size_t i = 0; i < n;) {
        uint8_t ch = p[i++];
        if (!ch) return false;
        if (ch == '{') depth++;
        if (ch == '}' && --depth == 0) return JRClipRichEnd(p, n, i);
        if (ch != '\\') continue;
        if (i >= n || !p[i]) return false;
        if (n - i >= 4 && !memcmp(p + i, "bin", 3) && p[i + 3] >= '0' && p[i + 3] <= '9') {
            i += 3;
            size_t length;
            if (!JRClipDecimal(p, n, &i, &length)) return false;
            if (i < n && p[i] == ' ') i++;
            if (length > n - i) return false;
            i += length;
        } else i++;
    }
    return false;
}

// CF_HTML uses UTF-8 byte positions including its ASCII header. Return only
// the public HTML, never the header's SourceURL or other producer metadata.
static inline bool JRClipHTMLBody(const uint8_t *p, size_t n, JRClipPart *html) {
    if (!n || p[n - 1] || memchr(p, 0, n - 1)) return false;
    const char *keys[] = {"StartHTML:", "EndHTML:", "StartFragment:", "EndFragment:"};
    size_t fields[4] = {0}, limit = n < 4096 ? n : 4096, header = 0;
    unsigned seen = 0;
    for (size_t i = 0; i < limit && p[i] != '<';) {
        size_t line = i;
        while (i < limit && p[i] != '\r' && p[i] != '\n') i++;
        if (i == limit) break;
        for (unsigned k = 0; k < 4; k++) {
            size_t length = strlen(keys[k]), pos = line + length;
            if (pos > i || memcmp(p + line, keys[k], length)) continue;
            if (seen & (1u << k)) return false;
            seen |= 1u << k;
            while (pos < i && (p[pos] == ' ' || p[pos] == '\t')) pos++;
            if (k < 2 && i - pos == 2 && p[pos] == '-' && p[pos + 1] == '1') fields[k] = SIZE_MAX;
            else if (!JRClipDecimal(p, i, &pos, &fields[k]) || pos != i) return false;
            header = i + 1;
        }
        while (i < limit && (p[i] == '\r' || p[i] == '\n')) i++;
        if ((seen & 1) && i >= fields[0]) break;
    }
    if (seen != 3 && seen != 15) return false;
    size_t first = fields[0] == SIZE_MAX ? fields[2] : fields[0];
    size_t last = fields[1] == SIZE_MAX ? n - 1 : fields[1];
    if (first < header || first >= last || last >= n || !JRClipRichEnd(p, n, last)) return false;
    if (seen == 15 && (fields[2] < first || fields[3] < fields[2] || fields[3] > last)) return false;
    if (fields[0] == SIZE_MAX) last = fields[3];
    if (first >= last) return false;
    *html = (JRClipPart){p + first, last - first};
    return true;
}

static inline uint32_t JRClipCRC(const uint8_t *p, size_t n) {
    static const uint32_t table[] = {
        0,0x1db71064,0x3b6e20c8,0x26d930ac,0x76dc4190,0x6b6b51f4,0x4db26158,0x5005713c,
        0xedb88320,0xf00f9344,0xd6d6a3e8,0xcb61b38c,0x9b64c2b0,0x86d3d2d4,0xa00ae278,0xbdbdf21c
    };
    uint32_t value = UINT32_MAX;
    for (size_t i = 0; i < n; i++) {
        value ^= p[i];
        value = table[value & 15] ^ (value >> 4);
        value = table[value & 15] ^ (value >> 4);
    }
    return ~value;
}

static inline bool JRClipPNGValid(const uint8_t *p, size_t n) {
    static const uint8_t magic[] = {137,80,78,71,13,10,26,10};
    if (n < 45 || memcmp(p, magic, 8) || JRClipBE32(p + 8) != 13 || memcmp(p + 12, "IHDR", 4)) return false;
    uint64_t area = (uint64_t)JRClipBE32(p + 16) * JRClipBE32(p + 20);
    if (!area || area > 134217728) return false;
    bool pixels = false;
    for (size_t pos = 8; n - pos >= 12;) {
        size_t count = JRClipBE32(p + pos);
        const uint8_t *tag = p + pos + 4;
        if (count > n - pos - 12 || count > 0x7fffffff ||
            JRClipCRC(tag, count + 4) != JRClipBE32(tag + count + 4)) return false;
        if (pos != 8 && !memcmp(tag, "IHDR", 4)) return false;
        if (!memcmp(tag, "IDAT", 4) && count) pixels = true;
        if (!memcmp(tag, "IEND", 4)) return !count && pixels && pos + 12 == n;
        pos += count + 12;
    }
    return false;
}

typedef struct {
    uint32_t width, height, bpp, colors, mask[4];
    size_t stride;
    bool topDown;
    const uint8_t *palette, *pixels;
} JRClipBitmap;

static inline bool JRClipReadBitmap(const uint8_t *p, size_t n, bool v5, JRClipBitmap *out) {
    if (n < 40) return false;
    uint32_t size = JRClipLE32(p), w = JRClipLE32(p + 4), h = JRClipLE32(p + 8);
    if ((size != 40 && size != 108 && size != 124) || size > n ||
        (v5 && size != 124) || JRClipLE16(p + 12) != 1 || !w || !h) return false;
    if (size == 124 && (JRClipLE32(p + 112) || JRClipLE32(p + 116) ||
        JRClipLE32(p + 56) == 0x4c494e4b || JRClipLE32(p + 56) == 0x4d424544)) return false;
    JRClipBitmap b = {0};
    b.width = w;
    b.topDown = h > INT32_MAX;
    b.height = b.topDown ? 0u - h : h;
    if ((uint64_t)b.width * b.height > 134217728) return false;
    unsigned bits = JRClipLE16(p + 14), compression = JRClipLE32(p + 16);
    if (bits != 1 && bits != 4 && bits != 8 && bits != 16 && bits != 24 && bits != 32) return false;
    if (compression && !(compression == 3 && (bits == 16 || bits == 32))) return false;
    b.bpp = bits;
    b.stride = (size_t)(((uint64_t)w * bits + 31) / 32 * 4);
    b.colors = JRClipLE32(p + 32);
    if (!b.colors && bits <= 8) b.colors = 1u << bits;
    if (b.colors > 65536 || (bits <= 8 && b.colors > (1u << bits))) return false;
    size_t base = size + ((compression && size == 40) ? 12 : 0);
    size_t first = base + b.colors * 4;
    uint64_t length = (uint64_t)b.stride * b.height;
    if (first > n || length != n - first || (JRClipLE32(p + 20) && JRClipLE32(p + 20) != length)) return false;
    if (compression) {
        uint32_t claimed = 0;
        for (unsigned c = 0; c < (size == 40 ? 3u : 4u); c++) {
            uint32_t m = JRClipLE32(p + 40 + 4*c);
            if (!m && c == 3) break;
            if (!m || (m & claimed) || (bits == 16 && m > 65535) || ((m + (m & (0u - m))) & m)) return false;
            claimed |= m;
            b.mask[c] = m;
        }
    } else if (bits == 16) {
        b.mask[0] = 0x7c00; b.mask[1] = 0x03e0; b.mask[2] = 0x001f;
    }
    b.palette = p + base;
    b.pixels = p + first;
    *out = b;
    return true;
}

static inline bool JRClipPixels(const JRClipBitmap *b, uint8_t *rgba, size_t size) {
    if ((uint64_t)b->width * b->height * 4 != size) return false;
    for (size_t y = 0; y < b->height; y++) {
        const uint8_t *row = b->pixels + (b->topDown ? y : b->height - 1 - y) * b->stride;
        for (size_t x = 0; x < b->width; x++, rgba += 4) {
            if (b->mask[0]) {
                uint32_t value = b->bpp == 16 ? JRClipLE16(row + 2*x) : JRClipLE32(row + 4*x);
                for (unsigned c = 0; c < 4; c++) {
                    uint32_t m = b->mask[c];
                    rgba[c] = m ? (uint8_t)(((uint64_t)(value & m)*255 + m/2)/m) : 255;
                }
            } else {
                const uint8_t *pixel;
                if (b->bpp <= 8) {
                    size_t bit = x * b->bpp;
                    unsigned index = (row[bit/8] >> (8 - b->bpp - bit%8)) & ((1u << b->bpp) - 1);
                    if (index >= b->colors) return false;
                    pixel = b->palette + 4*index;
                } else pixel = row + x*(b->bpp/8);
                rgba[0] = pixel[2]; rgba[1] = pixel[1]; rgba[2] = pixel[0]; rgba[3] = 255;
            }
        }
    }
    return true;
}

static inline bool JRClipUnpack(const uint8_t *data, size_t n, JRClipPart parts[JRClipKinds]) {
    for (unsigned i = 0; i < JRClipKinds; i++) parts[i] = (JRClipPart){0};
    size_t pos = 0;
    while (pos < n) {
        if (n - pos < 9) return false;
        unsigned kind = data[pos++];
        uint64_t size = JRClipLE32(data + pos) | (uint64_t)JRClipLE32(data + pos + 4) << 32;
        pos += 8;
        if (!kind || kind >= JRClipKinds || parts[kind].bytes || !size || size > n - pos) return false;
        const uint8_t *p = data + pos;
        JRClipPart part = {p, (size_t)size};
        JRClipBitmap bitmap;
        switch (kind) {
            case JRClipText: if (!JRClipTextValid(p, part.size)) return false; break;
            case JRClipHTML: if (!JRClipHTMLBody(p, part.size, &part)) return false; break;
            case JRClipRTF: if (!JRClipRTFValid(p, part.size)) return false; break;
            case JRClipPNG: if (!JRClipPNGValid(p, part.size)) return false; break;
            default: if (!JRClipReadBitmap(p, part.size, kind == JRClipDIB5, &bitmap)) return false;
        }
        parts[kind] = part;
        pos += (size_t)size; // HTML returns a view of the body, not the complete record.
    }
    return n != 0;
}
