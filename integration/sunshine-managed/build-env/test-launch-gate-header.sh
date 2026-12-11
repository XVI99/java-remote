#!/usr/bin/env bash
# Compile and run the standalone launch-gate check (header only; nothing from Sunshine is linked or started).
set -euo pipefail
unset MSYS2_ARG_CONV_EXCL MSYS2_ENV_CONV_EXCL
ROOT=/f/remoteConnect/java-remote
SRC="$ROOT/tools/sunshine-build-src"
HERE="$ROOT/integration/sunshine-managed/build-env"
OUT="$ROOT/tools/sunshine-build/jrc-gate"
test "$(cygpath -m "$SRC")" = "F:/remoteConnect/java-remote/tools/sunshine-build-src"
test -f "$SRC/src/jrc_launch_gate.hpp"
mkdir -p "$OUT"
GATE_HEADER="$(cygpath -m "$SRC/src/jrc_launch_gate.hpp")"
g++ -std=c++23 -Wall -Wextra -Wpedantic -O2 "-DJRC_GATE_HEADER=\"$GATE_HEADER\"" "$HERE/jrc_launch_gate_check.cpp" -o "$OUT/jrc_launch_gate_check.exe"
"$OUT/jrc_launch_gate_check.exe"
