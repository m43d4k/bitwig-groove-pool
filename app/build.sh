#!/bin/sh
set -eu

app_dir=$(CDPATH='' cd -- "$(dirname -- "$0")" && pwd)
swift build --package-path "$app_dir" --configuration release "$@"
bin_dir=$(swift build --package-path "$app_dir" --configuration release --show-bin-path "$@")
bundle="$app_dir/build/Groove Pool.app/Contents"

mkdir -p "$bundle/MacOS"
cp "$bin_dir/GroovePool" "$bundle/MacOS/GroovePool"
cp "$app_dir/Info.plist" "$bundle/Info.plist"
printf '%s\n' "$app_dir/build/Groove Pool.app"
