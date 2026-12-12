#!/usr/bin/env bash
# Read-only: show what the installed static Qt packages declare as dependencies, and which pkg-config modules exist.
set -uo pipefail
for pkg in mingw-w64-ucrt-x86_64-qt6-static mingw-w64-ucrt-x86_64-qt6-base-static mingw-w64-ucrt-x86_64-qt6-svg-static; do
  echo "== $pkg =="; pacman -Qi "$pkg" 2>/dev/null | grep -E "^(Version|Depends On|Required By)" || echo "not installed"
done
echo "== static-relevant modules present =="
for m in harfbuzz freetype2 fontconfig libpng zlib zstd double-conversion brotli libb2 libpcre2-8 libpcre2-16 libpcre2-32 sqlite3 icu-uc icu-i18n libjpeg libtiff-4 libwebp libglvnd egl opengl; do
  printf '%-18s %s\n' "$m" "$(pkg-config --modversion "$m" 2>/dev/null || echo MISSING)"
done
echo "== harfbuzz packages available =="
pacman -Ss 'ucrt-x86_64.*(harfbuzz|freetype|double-conversion|libb2|brotli|icu|qt6-base-static|graphite)' | grep -E '^(ucrt64|    )' | head -30
