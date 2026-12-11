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

xcodebuild -project "$project" -scheme 'JavaRemote iPad' -configuration Release \
    -sdk "$sdk" -destination "$destination" -derivedDataPath "$output/DerivedData" \
    -onlyUsePackageVersionsFromResolvedFile CODE_SIGNING_ALLOWED=NO build

app="$output/DerivedData/Build/Products/Release-$sdk/JavaRemote.app"
[[ -f "$app/Info.plist" && -x "$app/JavaRemote" ]]
if [[ $mode == --simulator ]]; then
    printf 'Simulator app: %s\n' "$app"
    exit 0
fi

xcrun lipo -verify_arch arm64 "$app/JavaRemote"
package="$output/Packaging"
mkdir -p -- "$package/Payload"
ditto "$app" "$package/Payload/JavaRemote.app"
(
    cd -- "$package"
    ditto -c -k --norsrc --keepParent Payload "$output/JavaRemote-unsigned.ipa"
)
shasum -a 256 "$output/JavaRemote-unsigned.ipa"
