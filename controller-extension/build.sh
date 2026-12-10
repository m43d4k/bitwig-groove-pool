#!/bin/sh
set -eu

extension_dir=$(CDPATH='' cd -- "$(dirname -- "$0")" && pwd)
build_dir="$extension_dir/build/launcher"
bitwig_app=${1:-'/Applications/Bitwig Studio.app'}
java_dir="$bitwig_app/Contents/Java"
classes="$build_dir/classes"
services="$classes/META-INF/services"

mkdir -p "$services"
javac --release 25 -cp "$java_dir/bitwig.jar:$java_dir/libs.jar" -d "$classes" "$extension_dir"/src/*.java
printf '%s\n' groovepool.GroovePoolDefinition > "$services/com.bitwig.extension.ExtensionDefinition"
jar --create --file "$extension_dir/build/GroovePool.bwextension" -C "$classes" .
printf '%s\n' "$extension_dir/build/GroovePool.bwextension"
