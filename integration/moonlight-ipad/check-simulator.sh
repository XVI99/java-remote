#!/usr/bin/env bash
set -euo pipefail
here="$(cd "$(dirname "$0")" && pwd -P)"
xcrun --sdk macosx clang -fobjc-arc -framework Foundation -framework CoreGraphics \
    "$here/verification/display_test.m" -o "$RUNNER_TEMP/jr-display-test"
"$RUNNER_TEMP/jr-display-test"
xcrun --sdk macosx clang -std=c11 "$here/verification/quality_test.c" -o "$RUNNER_TEMP/jr-quality-test"
"$RUNNER_TEMP/jr-quality-test"
xcrun --sdk macosx clang -std=c11 -Wall -Wextra -Werror "$here/verification/clipboard_test.c" -o "$RUNNER_TEMP/jr-clipboard-test"
"$RUNNER_TEMP/jr-clipboard-test"
xcrun --sdk macosx clang -fobjc-arc -framework Foundation -framework CoreGraphics \
    "$here/verification/clipboard_protocol_test.m" -o "$RUNNER_TEMP/jr-clipboard-protocol"
"$RUNNER_TEMP/jr-clipboard-protocol"
xcrun --sdk macosx clang -std=c11 -Wall -Wextra -Werror "$here/verification/file_flow_test.c" -o "$RUNNER_TEMP/jr-file-flow"
"$RUNNER_TEMP/jr-file-flow"
xcrun --sdk macosx clang -fobjc-arc -framework Foundation \
    "$here/verification/file_protocol_test.m" -o "$RUNNER_TEMP/jr-file-protocol"
"$RUNNER_TEMP/jr-file-protocol"
xcrun --sdk macosx clang -fobjc-arc -framework Foundation \
    "$here/verification/file_storage_test.m" -o "$RUNNER_TEMP/jr-file-storage"
"$RUNNER_TEMP/jr-file-storage"
xcrun --sdk macosx clang -fobjc-arc -framework Foundation -framework Security \
    "$here/verification/file_proof_test.m" -o "$RUNNER_TEMP/jr-file-proof"
"$RUNNER_TEMP/jr-file-proof"
src=tools/moonlight-ipad-build-src
out="$RUNNER_TEMP/jr-simulator"
udid=$(xcrun simctl list devices available -j | python3 -c '
import sys, json
devices = json.load(sys.stdin)["devices"]
for runtime in sorted(devices, reverse=True):
    if ".iOS-" not in runtime: continue
    candidates = [d for d in devices[runtime] if d["name"].startswith("iPad")]
    if candidates:
        print(next((d for d in candidates if "11-inch" in d["name"]), candidates[0])["udid"])
        break
')
if [[ -z "$udid" ]]; then
    echo "No iPad simulator installed."
    exit 1
fi
bash "$src/build-ios.sh" --simulator "$out"
xcrun simctl boot "$udid"
app="$out/DerivedData/Build/Products/Release-iphonesimulator/giantsRemote.app"
xcrun simctl bootstatus "$udid" -b
xcrun simctl install "$udid" "$app"
mkdir -p screenshots
bundle=io.javaremote.ipad.preview
for appearance in light dark; do
    xcrun simctl ui "$udid" appearance "$appearance"
    xcrun simctl launch --terminate-running-process "$udid" "$bundle" -AppleLanguages '(zh-Hans)' -AppleLocale zh_CN
    sleep 7
    xcrun simctl io "$udid" screenshot "screenshots/$appearance.png"
    xcrun simctl spawn "$udid" launchctl list | grep -F "$bundle"
    xcrun simctl launch --terminate-running-process "$udid" "$bundle" -AppleLanguages '(zh-Hans)' -AppleLocale zh_CN -jrShowQuality
    sleep 4
    xcrun simctl io "$udid" screenshot "screenshots/settings-$appearance.png"
done
python3 -c 'import sys, subprocess; sys.exit(subprocess.run(sys.argv[1:], timeout=35).returncode)' xcrun simctl spawn "$udid" log show --style compact --last 45s --predicate \
    'process == "giantsRemote" AND (eventMessage CONTAINS "Unable to simultaneously satisfy constraints" OR eventMessage CONTAINS "uncaught exception")' > "$out/layout.log"
if grep -E 'Unable to simultaneously satisfy constraints|uncaught exception' "$out/layout.log"; then exit 1; fi
