#!/usr/bin/env bash
set -euo pipefail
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
xcrun simctl boot "$udid"
trap 'xcrun simctl shutdown "$udid" || true' EXIT
bash "$src/build-ios.sh" --simulator "$out"
app="$out/DerivedData/Build/Products/Release-iphonesimulator/JavaRemote.app"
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
done
xcrun simctl spawn "$udid" log show --style compact --last 45s --predicate \
    'process == "JavaRemote" AND (eventMessage CONTAINS "Unable to simultaneously satisfy constraints" OR eventMessage CONTAINS "uncaught exception")' > "$out/layout.log"
if grep -E 'Unable to simultaneously satisfy constraints|uncaught exception' "$out/layout.log"; then exit 1; fi
