#!/bin/sh
set -eu

app_dir=$(CDPATH='' cd -- "$(dirname -- "$0")" && pwd)
swift build --package-path "$app_dir" --configuration release "$@"
bin_dir=$(swift build --package-path "$app_dir" --configuration release --show-bin-path "$@")
bundle="$app_dir/build/Groove Pool.app"
contents="$bundle/Contents"

mkdir -p "$contents/MacOS" "$contents/Resources"
cp "$bin_dir/GroovePool" "$contents/MacOS/GroovePool"
cp "$app_dir/Info.plist" "$contents/Info.plist"
cp "$app_dir/Resources/AppIcon.icns" "$app_dir/Resources/Assets.car" "$contents/Resources/"
codesign --force --sign - "$bundle"
touch "$bundle"
printf '%s\n' "$bundle"
