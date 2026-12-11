#!/usr/bin/env bash
# Phase B5: stage the official portable layout with CMake's own install rules (no installer, no service script is run).
# Only the runtime components are staged: sunshine.exe, its hardening DLL and the assets/web UI + shaders.
# Service/firewall/installer scripts and auxiliary tools are deliberately not staged for the managed profile.
set -euo pipefail
unset MSYS2_ARG_CONV_EXCL MSYS2_ENV_CONV_EXCL   # see 04-build-sunshine.sh: native tools need normal path conversion
ROOT=/f/remoteConnect/java-remote
BUILD="$ROOT/tools/sunshine-build"
STAGE="$ROOT/tools/sunshine-jrc-stage-display-reconnect"
test "$(cygpath -m "$BUILD")" = "F:/remoteConnect/java-remote/tools/sunshine-build" || { echo "unexpected build path"; exit 2; }
test "$(cygpath -m "$STAGE")" = "F:/remoteConnect/java-remote/tools/sunshine-jrc-stage-display-reconnect" || { echo "unexpected stage path"; exit 2; }
test -f "$BUILD/sunshine.exe"
test ! -e "$STAGE" || { echo "staging destination already exists; choose a fresh location before staging"; exit 2; }
mkdir "$STAGE"
# No --component filter: upstream's web-UI and common-asset install rules are uncomponented and would be skipped.
cmake --install "$BUILD" --prefix "$STAGE" --strip
# --strip matches upstream release packaging (CPACK_STRIP_FILES); no code signing is available or claimed here.
# Then keep only what the managed profile may run: the executable, its hardening DLL and runtime assets.
rm -rf "$STAGE/tools" "$STAGE/scripts"
test -d "$STAGE/assets/web"
echo "== staged tree =="
(cd "$STAGE" && find . -type f | sort)
echo "== staged bytes =="; du -sh "$STAGE"
echo "== STAGE PASS =="
