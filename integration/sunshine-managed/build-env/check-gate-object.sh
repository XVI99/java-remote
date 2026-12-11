#!/usr/bin/env bash
# Fast syntax/object check of the launch gate: compile only main.cpp in the existing build tree (no link, no run).
set -euo pipefail
unset MSYS2_ARG_CONV_EXCL MSYS2_ENV_CONV_EXCL
BUILD=/f/remoteConnect/java-remote/tools/sunshine-build
test "$(cygpath -m "$BUILD")" = "F:/remoteConnect/java-remote/tools/sunshine-build"
test -f "$BUILD/build.ninja"
ninja -C "$BUILD" CMakeFiles/sunshine.dir/src/main.cpp.obj
OBJ="$BUILD/CMakeFiles/sunshine.dir/src/main.cpp.obj"
ls -la "$OBJ"
echo "--- gate strings present in the object (UTF-8) ---"
for s in "refusing to start" "jrc_managed_mode = enabled" "refusesUnmanagedLaunch" "by double-click"; do
  printf '%-32s %s\n' "$s" "$(grep -a -c -F "$s" "$OBJ")"
done
echo "--- dialog text present as UTF-16LE (U+53D7 U+63A7 = '受控' => d7 53 a7 63) ---"
objdump -s "$OBJ" | tr -d ' \n' | grep -o -i -c 'd753a763' || true
echo "--- no MessageBox import issue: symbols referenced ---"
nm -u "$OBJ" | grep -i -E "MessageBoxW|getenv" || true
echo "OBJECT CHECK DONE"
