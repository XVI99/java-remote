#!/usr/bin/env bash
set -euo pipefail

root=$(cd -- "$(dirname -- "$0")" && pwd -P)
project="$root/Moonlight.xcodeproj"
mode=${1:---unsigned}
output=${2:-"$root/build-ipad"}
case "$mode" in
    --unsigned|--simulator) ;;
    *) printf '%s\n' 'Usage: bash build-ios.sh [--unsigned|--simulator] [new-output-directory]' >&2; exit 2 ;;
esac
if [[ $(uname -s) != Darwin ]] || ! command -v xcodebuild >/dev/null; then
    printf '%s\n' 'This build requires macOS with Xcode and the iOS SDK.' >&2
    exit 2
fi
sdk=iphoneos
destination='generic/platform=iOS'
if [[ $mode == --simulator ]]; then
    sdk=iphonesimulator
    destination='generic/platform=iOS Simulator'
fi
sdk_version=$(xcrun --sdk "$sdk" --show-sdk-version)
if (( ${sdk_version%%.*} < 26 )); then
    printf '%s\n' 'Use Xcode with iOS SDK 26 or later for the UIKit glass controls.' >&2
    exit 2
fi
if [[ ! -f "$project/project.pbxproj" || ! -f "$root/moonlight-common/moonlight-common-c/src/Limelight.h" ]]; then
    printf '%s\n' 'Use the prepared source archive with its locked submodules.' >&2
    exit 2
fi
mkdir -- "$output"
output=$(cd -- "$output" && pwd -P)

# Resize the same app artwork for every catalog slot, including the marketing icon.
catalog="$root/Limelight/Images.xcassets/AppIcon.appiconset"
python3 - "$catalog" "$root/JavaRemote.png" <<'PY'
from pathlib import Path
import json, subprocess, sys
path = Path(sys.argv[1])
for slot in json.loads((path/'Contents.json').read_text())['images']:
    if 'filename' in slot:
        pixels = str(int(float(slot['size'].split('x')[0]) * int(slot['scale'][:-1])))
        subprocess.run(['sips', '-z', pixels, pixels, sys.argv[2], '--out', str(path / slot['filename'])],
                       check=True, stdout=subprocess.DEVNULL)
PY
xcodebuild -quiet -project "$project" -scheme 'giantsRemote iPad' -configuration Release \
    -sdk "$sdk" -destination "$destination" -derivedDataPath "$output/DerivedData" \
    -onlyUsePackageVersionsFromResolvedFile ARCHS=arm64 CODE_SIGNING_ALLOWED=NO \
    'OTHER_CFLAGS=$(inherited) "-ffile-prefix-map=$(SRCROOT)=."' \
    'OTHER_CPLUSPLUSFLAGS=$(inherited) "-ffile-prefix-map=$(SRCROOT)=."' build

app="$output/DerivedData/Build/Products/Release-$sdk/giantsRemote.app"
[[ -f "$app/Info.plist" && -x "$app/giantsRemote" ]]
if [[ $mode == --simulator ]]; then
    printf 'Simulator app: %s\n' "$app"
    exit 0
fi

cp "$root/Lucide-LICENSE.txt" "$app/"
cp "$root/LICENSE.txt" "$app/Moonlight-LICENSE.txt"
xcrun lipo "$app/giantsRemote" -verify_arch arm64
# The existing public workflow uses its original artifact name. Only the
# transport filename is legacy. The bundle and local delivery use giantsRemote.
ipa="$output/giantsRemote-iPad.ipa"
if [[ ${GITHUB_WORKFLOW:-} == 'JavaRemote iPad' ]]; then
    ipa="$output/JavaRemote-iPad.ipa"
fi
package="$output/Packaging"
mkdir -p -- "$package/Payload"
ditto "$app" "$package/Payload/giantsRemote.app"
(
    cd -- "$package"
    ditto -c -k --norsrc --keepParent Payload "$ipa"
)
python3 "$root/verify-ipa.py" "$ipa"
