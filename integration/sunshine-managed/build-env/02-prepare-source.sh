#!/usr/bin/env bash
# Phase B2: materialize the pinned Sunshine source (plus its three submodules) and apply the reviewed patches.
# Git uses the user's existing proxy configuration; no fork, push, commit or upstream execution.
#   0001  managed runtime mode      (src/**, changes runtime behaviour; pinned by the Java launcher)
#   0002  skip WiX without .NET SDK (cmake/packaging only; build-system, no runtime effect)
#   0003  fail-closed launch gate   (src/main.cpp + new src/jrc_launch_gate.hpp; refuses any launch that is not the
#         launcher's fixed command line, so a double-click can never start ordinary upstream Sunshine; pinned by
#         the Java launcher and unit-tested standalone by build-env/test-launch-gate-header.sh)
#   0004  require the parsed managed mode before Sunshine can write or apply configuration.
#   0005  pin an optional managed capture source to a Windows display target.
#   0006  compose the approved physical targets into one DXGI stream with layout-checked input.
#   0007  report a live physical DXGI capture and its active encrypted video session.
#   0008  scope native privacy grants and encrypted client requests to that session.
#   0009  capture an owned virtual display within its live Windows lease.
#   0010  allow locally authorized physical screen privacy during a virtual display stream.
#   0011  release held input when the negotiated display canvas retires.
#   0012  expire canvas input using authenticated control heartbeats.
#   0013  resolve paired viewer picks against the current physical canvas.
#   0014  pace fixed physical SDR output at its negotiated 60 FPS rate.
#   0015  announce managed source switches on the negotiated encrypted control stream.
#   0016  expose paired display, privacy and clipboard services.
#   0017  retune the active encoder through encrypted feedback and report its target.
#   0018  scope text and privacy to the active controlling session.
#   0019  select a single validated display for an authenticated stream.
#   0020  replace video format and capture cadence inside a paired session.
#   0021  synchronize new text, rich text and image clipboard content.
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/../../.." && pwd)"      # java-remote
SRC="$ROOT/tools/sunshine-build-src"
PATCHES="$ROOT/integration/sunshine-managed/patches"
PIN="3ced505895a5ed9304e46915d419c51670dc403a"
declare -A PATCH_SHA=(
  ["0020-live-format.patch"]="7664e5372a3def81355f522ce1079e34562b70544e07db833dc2278eaf9e5beb"
  ["0021-clipboard.patch"]="9bed35106060c034be2759651772fbfd35f1cb84353f4c4d8d96a1459a75810b"
  ["0001-jrc-managed-mode.patch"]="c555bfb4e2bc5379dcfbcde45890777dba7127e70556135ce7fe1abba8e048b9"
  ["0002-build-skip-wix-without-dotnet-sdk.patch"]="0722f2bb863ce911d9e05bbf2cd56e931429b4494aee37f1078b32cebbef8f05"
  ["0003-fail-closed-launch.patch"]="45cc41f58e7e331cb88e683a7813669f7b44e706ee5ac3464c5d6db090916da6"
  ["0004-require-effective-managed-mode.patch"]="d9cb8fffabcf812b9204370ffe3955b236ab52f2933f66bb9e27d6562d8462a2"
  ["0005-stable-display-target.patch"]="e1d7014cc1b2691cab5b81fab4dac8e214aae8642647d945e7cd3d35180432aa"
  ["0006-direct-desktop-canvas.patch"]="9d7e7b386fc074471985ba966b3aabfaa3f5d7faca2836386f92079d2094dd7e"
  ["0007-physical-capture-lease.patch"]="5e9e427a5cd06d98459bdbedcd68d9c51b86e13e3b24c6211210cb1a033416fc"
  ["0008-managed-privacy-requests.patch"]="7e58579555b842863b80485bae2cbb38e32e24af3cead8ebd0d5fbbb50322412"
  ["0009-owned-virtual-display.patch"]="dc34ab037f81da5b510a2147c1ec12b3cfeff24e04ec6845b5be7a40296bda93"
  ["0010-virtual-display-privacy.patch"]="b19ba2fa7e1a314c2cf811bc2e880e32cb10530573a1b45f69b3844f4099569b"
  ["0011-retire-canvas-input.patch"]="2603e9b5494010597aa8c925227e87c90884fb0367b16d7d657f923ab9f092c9"
  ["0012-canvas-control-heartbeat.patch"]="a440124be8469f4e836ea11c8f1528349f3a436ef38dabaadf9d78eeb8d1f938"
  ["0013-canvas-point-selection.patch"]="4c7a2009098b9d5d4cea54455ed450e5b7e6f3e6b5d309a0b88b7ba4684618e6"
  ["0014-pace-fixed-physical-display.patch"]="1d9e58974d7b49f49d0c92141f5e819a9e71a4358ea12331319bc68efd7aec11"
  ["0015-reconnect-after-display-switch.patch"]="6ca7150f81d738052a9ba08b021e8a37af3de68a4220d746299b34876a0d6919"
  ["0019-single-display-stream.patch"]="8f267ac201fde9f21d401032eec4367491c01b9abea031df2fd0b05eeefb44bb"
  ["0018-session-access.patch"]="d78bb6524a6f89b0c3298f56d7567aab1a247b685596985fa89414c61ca89fc9"
  ["0017-live-rate.patch"]="0832993ffa5858f7311e3cde6d8c485fac96dbeeaba718651f91821a6c231988"
  ["0016-desktop-services.patch"]="9c9c591b33c91e20a99315ac96e54272184e321be9adbb465dd07869513ffbc4"
)
ORDER=("0001-jrc-managed-mode.patch" "0002-build-skip-wix-without-dotnet-sdk.patch" "0003-fail-closed-launch.patch"
  "0004-require-effective-managed-mode.patch" "0005-stable-display-target.patch" "0006-direct-desktop-canvas.patch"
  "0007-physical-capture-lease.patch" "0008-managed-privacy-requests.patch" "0009-owned-virtual-display.patch"
  "0010-virtual-display-privacy.patch" "0011-retire-canvas-input.patch" "0012-canvas-control-heartbeat.patch"
  "0013-canvas-point-selection.patch" "0014-pace-fixed-physical-display.patch" "0015-reconnect-after-display-switch.patch"
  "0016-desktop-services.patch"
  "0017-live-rate.patch"
  "0018-session-access.patch"
  "0019-single-display-stream.patch"
  "0020-live-format.patch"
  "0021-clipboard.patch")

if [ -e "$SRC/.git" ]; then
  echo "source tree exists: $SRC"
else
  mkdir -p "$(dirname "$SRC")"
  git clone --no-checkout --filter=blob:none https://github.com/LizardByte/Sunshine.git "$SRC"
fi
cd "$SRC"
git config core.autocrlf false
git config core.symlinks false
if ! git cat-file -e "$PIN^{commit}" 2>/dev/null; then
  git fetch --depth 1 origin "$PIN"
fi
if [ "$(git rev-parse HEAD)" != "$PIN" ]; then
  git checkout --detach "$PIN"
fi
test "$(git rev-parse HEAD)" = "$PIN"

# Find which exact prefix is present. Later patches change earlier hunks, so checking each reverse independently fails.
scratch="$(mktemp -d)"
trap 'rm -f -- "$scratch/index"; rmdir -- "$scratch"' EXIT
expected_git() {
  GIT_INDEX_FILE="$scratch/index" git "$@"
}
expected_git read-tree "$PIN"
applied=-1
if expected_git diff --quiet --ignore-submodules=all --; then
  applied=0
fi
for i in "${!ORDER[@]}"; do
  name="${ORDER[$i]}"
  file="$PATCHES/$name"
  echo "${PATCH_SHA[$name]}  $file" | sha256sum -c -
  expected_git apply --cached "$file"
  if expected_git diff --quiet --ignore-submodules=all --; then
    applied=$((i+1))
  fi
done
if (( applied < 0 )); then
  echo "working source differs from the locked baseline and all reviewed patch prefixes" >&2
  exit 2
fi
for name in "${ORDER[@]:applied}"; do
  git apply --check "$PATCHES/$name"
  git apply "$PATCHES/$name"
  echo "applied: $name"
done
expected_git diff --exit-code --ignore-submodules=all --

# Both peers compile the same native clipboard wire implementation.
CLIP="$ROOT/integration/sunshine-managed/desktop-services/jrc_clipboard.hpp"
echo "c9ed46cd6ad3d377a7eaecbf43bc5a470dcac0f30307c881a375b9374b2b6107  $CLIP" | sha256sum -c -
test ! -L "$SRC/src/jrc_clipboard.hpp"
cp "$CLIP" "$SRC/src/jrc_clipboard.hpp"
git submodule update --init --depth 1 --recursive
echo "--- submodules ---"
git submodule status --recursive
echo "--- patched files ---"
git status --porcelain --untracked-files=no
test "$(git status --porcelain --untracked-files=no | wc -l)" -eq 23
grep -q 'jrcScreen' src/nvhttp.cpp
grep -q 'capture_canvas(selected_screen)' src/platform/windows/display_vram.cpp
test -f src/jrc_adaptive_rate.hpp
grep -q 'jrc::session_rate' src/video.cpp
test "$(git status --porcelain | grep -c '^?? src/jrc_launch_gate.hpp$')" -eq 1
test "$(git status --porcelain | grep -c '^?? src/jrc_display_target.hpp$')" -eq 1
test "$(git status --porcelain | grep -c '^?? src/platform/windows/jrc_canvas.h$')" -eq 1
test "$(git status --porcelain | grep -c '^?? src/jrc_capture_lease.hpp$')" -eq 1
test "$(git status --porcelain | grep -c '^?? src/jrc_privacy_intent.hpp$')" -eq 1
grep -q "jrc::decide_launch(argc, argv)" src/main.cpp
grep -q "inline launch_decision decide_launch" src/jrc_launch_gate.hpp
grep -q "effective jrc_managed_mode must be enabled" src/config.cpp
echo "--- source ready ---"
git rev-parse HEAD
