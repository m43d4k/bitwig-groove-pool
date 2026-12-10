#!/bin/sh
set -eu

extension_dir=$(CDPATH='' cd -- "$(dirname -- "$0")" && pwd)
build_dir="$extension_dir/build"
bitwig_app=${1:-'/Applications/Bitwig Studio.app'}
java_dir="$bitwig_app/Contents/Java"
mkdir -p "$build_dir"
scratch=$(mktemp -d "${TMPDIR:-/tmp}/groove-pool-launcher.XXXXXX")
trap 'rm -rf "$scratch"' EXIT
classes="$scratch/classes"
services="$classes/META-INF/services"

mkdir -p "$services"
javac --release 25 -cp "$java_dir/bitwig.jar:$java_dir/libs.jar" -d "$classes" "$extension_dir"/src/*.java
printf '%s\n' groovepool.GroovePoolDefinition > "$services/com.bitwig.extension.ExtensionDefinition"
jar --create --file "$scratch/GroovePool.bwextension" -C "$classes" .
mv "$scratch/GroovePool.bwextension" "$build_dir/GroovePool.bwextension"
printf '%s\n' "$build_dir/GroovePool.bwextension"
