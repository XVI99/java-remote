#!/usr/bin/env bash
# Phase B3: first-run initialisation and UCRT64 toolchain install inside MSYS2 (pacman verifies package signatures).
# Invoked through msys2_shell.cmd -ucrt64 -defterm -no-start -here -c "bash <this script>".
set -euo pipefail
unset MSYS2_ARG_CONV_EXCL MSYS2_ENV_CONV_EXCL   # see 04-build-sunshine.sh
OUT_DIR="$(cd "$(dirname "$0")" && pwd -P)"
export CHERE_INVOKING=enabled_from_arguments
cd "$OUT_DIR"

echo "== environment =="; echo "MSYSTEM=$MSYSTEM MINGW_PREFIX=$MINGW_PREFIX"; uname -sr

# Respect caller proxy settings. Never print proxy URLs or credentials.
# Mirror lists are left exactly as shipped: all official mirrors are enabled and pacman falls through them in order.

# Keyring: the base archive ships an initialised keyring; only initialise if it is genuinely empty.
if ! pacman-key --list-keys 2>/dev/null | grep -q '^pub'; then
  echo "== initialising pacman keyring =="; pacman-key --init; pacman-key --populate msys2
fi

echo "== pacman -Syu (may need a second pass after a runtime update) =="
for pass in 1 2 3; do
  set +e
  pacman -Syu --noconfirm --overwrite '*'; rc=$?
  set -e
  echo "pass $pass rc=$rc"
  if pacman -Qu 2>/dev/null | grep -q .; then continue; fi
  break
done

echo "== installing UCRT64 build dependencies =="
pacman -S --noconfirm --needed --overwrite '*' \
  git \
  mingw-w64-ucrt-x86_64-toolchain \
  mingw-w64-ucrt-x86_64-cmake \
  mingw-w64-ucrt-x86_64-ninja \
  mingw-w64-ucrt-x86_64-qt6-static \
  mingw-w64-ucrt-x86_64-boost \
  mingw-w64-ucrt-x86_64-cppwinrt \
  mingw-w64-ucrt-x86_64-curl-winssl \
  mingw-w64-ucrt-x86_64-miniupnpc \
  mingw-w64-ucrt-x86_64-onevpl \
  mingw-w64-ucrt-x86_64-openssl \
  mingw-w64-ucrt-x86_64-opus \
  mingw-w64-ucrt-x86_64-nlohmann-json \
  mingw-w64-ucrt-x86_64-MinHook \
  mingw-w64-ucrt-x86_64-libtiff \
  mingw-w64-ucrt-x86_64-harfbuzz \
  mingw-w64-ucrt-x86_64-freetype \
  mingw-w64-ucrt-x86_64-zstd \
  mingw-w64-ucrt-x86_64-double-conversion

echo "== tool versions =="
gcc --version | head -1
cmake --version | head -1
ninja --version
echo "qt6-static: $(ls -d "$MINGW_PREFIX"/qt6-static 2>/dev/null || echo missing)"
node --version 2>/dev/null || true

echo "== recording package database =="
pacman -Q | sort > msys2-packages.txt
pacman -Q | grep -E '^(gcc|mingw-w64-ucrt-x86_64-(gcc|cmake|ninja|qt6-static|boost|cppwinrt|curl-winssl|miniupnpc|onevpl|openssl|opus|MinHook|qt6-base|qt6-svg|qt6-tools|mesa-common|ffmpeg)) ' > msys2-key-packages.txt || true
cat msys2-key-packages.txt
echo "== done =="
