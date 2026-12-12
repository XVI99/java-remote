#!/usr/bin/env bash
# Phase B3b: dependencies that upstream's CI list omits but its CMake requires (reported by configure, added explicitly).
set -euo pipefail
unset MSYS2_ARG_CONV_EXCL MSYS2_ENV_CONV_EXCL   # see 04-build-sunshine.sh
export CHERE_INVOKING=enabled_from_arguments
OUT_DIR="$(cd "$(dirname "$0")" && pwd -P)"
pacman -S --noconfirm --needed --overwrite '*' \
  mingw-w64-ucrt-x86_64-libtiff \
  mingw-w64-ucrt-x86_64-harfbuzz \
  mingw-w64-ucrt-x86_64-freetype \
  mingw-w64-ucrt-x86_64-zstd \
  mingw-w64-ucrt-x86_64-double-conversion
pacman -Q | sort > "$OUT_DIR/msys2-packages.txt"
pacman -Q | grep -E '^(gcc|mingw-w64-ucrt-x86_64-(gcc|cmake|ninja|qt6-static|boost|cppwinrt|curl-winssl|miniupnpc|onevpl|libvpl|openssl|opus|nlohmann-json|MinHook|libtiff|harfbuzz|freetype|zstd|double-conversion|qt6-base|qt6-svg|qt6-tools|mesa-common|ffmpeg)) ' > "$OUT_DIR/msys2-key-packages.txt" || true
grep -i tiff "$OUT_DIR/msys2-key-packages.txt"
echo "== extra deps done =="
