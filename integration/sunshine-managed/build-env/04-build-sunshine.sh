#!/usr/bin/env bash
# Phase B4: configure + compile the patched, pinned Sunshine source in an isolated build directory (UCRT64 / Ninja).
# Runs inside MSYS2 UCRT64 through run-ucrt64.cmd. The resulting sunshine.exe is never executed here.
set -euo pipefail
# The outer launcher exports MSYS2_ARG_CONV_EXCL='*' so Git-bash hands the script path to cmd.exe untouched.
# Inside MSYS2 normal POSIX->Windows argument conversion must be active again, otherwise native tools receive
# literal "/f/..." paths and resolve them against the current drive root (this once produced F:\f\remoteConnect\...).
unset MSYS2_ARG_CONV_EXCL MSYS2_ENV_CONV_EXCL
ROOT=/f/remoteConnect/java-remote
SRC="$ROOT/tools/sunshine-build-src"
BUILD="$ROOT/tools/sunshine-build"
CPM_CACHE="$ROOT/tools/cpm-cache"
NODE_DIR=/d/DevTools/node-v24.24.0-win-x64
NODE_NPM=D:/DevTools/node-v24.24.0-win-x64/npm.cmd
# glad's GL loader generator needs a native Python. MSYS2's minimal PATH drops non-system Windows entries,
# so accept an explicit hint or fall back to the first existing standard location (never installs anything).
PYTHON_EXE="${JRC_PYTHON:-}"
for candidate in "$PYTHON_EXE" "$(cygpath -u "$LOCALAPPDATA/Programs/Python/Python312/python.exe")" "$(command -v python || true)"; do
  if [ -n "$candidate" ] && [ -x "$candidate" ]; then PYTHON_EXE="$candidate"; break; fi
done
test -x "$PYTHON_EXE" || { echo "native python not found; set JRC_PYTHON"; exit 2; }
"$PYTHON_EXE" --version
PIN=3ced505895a5ed9304e46915d419c51670dc403a
# Guard against the path-conversion class of mistake: the build tree must resolve to exactly this Windows path.
test "$(cygpath -m "$BUILD")" = "F:/remoteConnect/java-remote/tools/sunshine-build" || { echo "unexpected build path: $(cygpath -m "$BUILD")"; exit 2; }
test "$(cygpath -m "$SRC")" = "F:/remoteConnect/java-remote/tools/sunshine-build-src" || { echo "unexpected source path: $(cygpath -m "$SRC")"; exit 2; }

echo "== environment =="; echo "MSYSTEM=$MSYSTEM MINGW_PREFIX=$MINGW_PREFIX"; nproc
gcc --version | head -1; cmake --version | head -1; ninja --version
export PATH="$NODE_DIR:$PATH"   # native Windows Node first; MSYS2's node package is intentionally not installed
node --version; npm --version
test -x "$NODE_DIR/node.exe"; test -f "$NODE_DIR/npm.cmd"
test "$(cd "$SRC" && git rev-parse HEAD)" = "$PIN"
test -f "$SRC/src/confighttp.cpp" && grep -q "jrc_managed_mode" "$SRC/src/config.cpp"   # patch 0001 present
grep -q "Dotnet SDK not found" "$SRC/cmake/packaging/windows_wix.cmake"                 # patch 0002 present
grep -q "jrc::decide_launch(argc, argv)" "$SRC/src/main.cpp"                           # patch 0003 present
grep -q "inline launch_decision decide_launch" "$SRC/src/jrc_launch_gate.hpp"
grep -q "effective jrc_managed_mode must be enabled" "$SRC/src/config.cpp"             # patch 0004 present
test "$(git -C "$SRC" status --porcelain | grep -c '^?? src/jrc_launch_gate.hpp$')" -eq 1
test "$(git -C "$SRC" status --porcelain | grep -c '^?? src/jrc_display_target.hpp$')" -eq 1
grep -q '"refusesUnmanagedLaunch":true' "$SRC/src/main.cpp"
grep -q '"stableDisplayTarget":true' "$SRC/src/main.cpp"
grep -q '"directDisplayCanvas":true' "$SRC/src/main.cpp"
grep -q '"displaySwitchReconnect":true' "$SRC/src/main.cpp"
test "$(git -C "$SRC" status --porcelain --untracked-files=no | wc -l)" -eq 20

# Existing local proxy only (same detection as the toolchain step); npm and git both honour these variables.
export http_proxy="" https_proxy=""
for candidate in http://127.0.0.1:7890 http://127.0.0.1:7897; do
  if curl --proxy "$candidate" --silent --fail --head --connect-timeout 5 --max-time 20 https://github.com/ >/dev/null 2>&1; then
    export http_proxy="$candidate" https_proxy="$candidate"; break
  fi
done
export npm_config_proxy="$https_proxy" npm_config_https_proxy="$https_proxy" npm_config_registry=https://registry.npmjs.org/
export NO_PROXY="127.0.0.1,localhost"
echo "proxy: ${https_proxy:-direct}"

export CPM_SOURCE_CACHE="$CPM_CACHE"
mkdir -p "$BUILD" "$CPM_CACHE"
rm -rf "$BUILD"/*      # clean configure every run; CPM downloads live in CPM_SOURCE_CACHE and are reused
cd "$SRC"

echo "== cmake configure =="
cmake -B "$BUILD" -G Ninja -S . \
  -DCMAKE_BUILD_TYPE=Release \
  -DBUILD_DOCS=OFF \
  -DBUILD_TESTS=OFF \
  -DBUILD_WERROR=OFF \
  -DSUNSHINE_ASSETS_DIR=assets \
  -DNPM="$NODE_NPM" \
  -DPython_EXECUTABLE="$PYTHON_EXE" \
  -DCPM_SOURCE_CACHE="$CPM_CACHE" \
  -DCPM_USE_LOCAL_PACKAGES=OFF
# WiX installer packaging is skipped by patches/0002 because this machine has a runtime-only dotnet (no SDK);
# the managed profile never ships an installer.
echo "== cmake build =="
cmake --build "$BUILD" --parallel "$(nproc)"
echo "== artifacts =="
ls -la "$BUILD"/sunshine.exe "$BUILD"/tools/*.exe
echo "== linkage (upstream CI rule: no toolchain-bin or unresolved DLLs) =="
ldd "$BUILD/sunshine.exe" | tee "$BUILD/sunshine.exe.ldd.txt"
if awk 'BEGIN{IGNORECASE=1} $1=="zlib1.dll"{next} $1 ~ /^minhook-detours\..*\.dll$/{next} $1 ~ /^api-ms-win-/{next} $1 ~ /^ext-ms-win-/{next} $0 ~ /=>[[:space:]]+not found/{print} $0 ~ /=>[[:space:]]+\/(clangarm64|clang64|mingw32|mingw64|ucrt64)\/bin\//{print}' "$BUILD/sunshine.exe.ldd.txt" | grep -q .; then
  echo "UNEXPECTED runtime dependencies for sunshine.exe"; exit 3
fi
echo "== BUILD PASS =="
