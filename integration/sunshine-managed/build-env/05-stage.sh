#!/usr/bin/env bash
# Phase B5: stage the official portable layout with CMake's own install rules (no installer, no service script is run).
# Only the runtime components are staged: sunshine.exe, its hardening DLL and the assets/web UI + shaders.
# Service/firewall/installer scripts and auxiliary tools are deliberately not staged for the managed profile.
set -euo pipefail
unset MSYS2_ARG_CONV_EXCL MSYS2_ENV_CONV_EXCL   # see 04-build-sunshine.sh: native tools need normal path conversion
ROOT="$(cd "$(dirname "$0")/../../.." && pwd -P)"
BUILD="$ROOT/tools/sunshine-build"
STAGE="$ROOT/tools/sunshine-jrc-stage-viewport"
test -f "$ROOT/integration/sunshine-managed/patches/0019-single-display-stream.patch"
test ! -L "$ROOT/tools" && test ! -L "$STAGE" || { echo "unexpected stage path"; exit 2; }
test -f "$BUILD/sunshine.exe"
test ! -e "$STAGE" || { echo "staging destination already exists; choose a fresh location before staging"; exit 2; }
# Install into an isolated scratch directory, then copy only known runtime files.
# Extra tools added by future CMake versions must never enter the managed tree.
mkdir -p "$ROOT/build"
INSTALL="$(mktemp -d "$ROOT/build/sunshine-install.XXXXXXXX")"
cmake --install "$BUILD" --prefix "$INSTALL" --strip
test -d "$INSTALL/assets/web"
mkdir "$STAGE"
# Bundler statistics include local source paths. Copy runtime files only.
cp "$INSTALL/sunshine.exe" "$INSTALL/zlib1.dll" "$STAGE/"
(cd "$INSTALL" && find assets -type f ! -name 'sunshine-esm-stats.json' -exec cp --parents {} "$STAGE/" \;)
test -d "$STAGE/assets/web"
echo "== staged tree =="
(cd "$STAGE" && find . -type f | sort)
echo "== staged bytes =="; du -sh "$STAGE"
echo "== STAGE PASS =="
