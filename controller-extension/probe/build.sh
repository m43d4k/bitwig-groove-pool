#!/bin/sh
set -eu

probe_dir=$(CDPATH='' cd -- "$(dirname -- "$0")" && pwd)
build_dir="$probe_dir/../build/probe"
bitwig_app=${1:-'/Applications/Bitwig Studio.app'}
bitwig_jar="$bitwig_app/Contents/Java/bitwig.jar"
classes="$build_dir/classes"
services="$classes/META-INF/services"

mkdir -p "$services"
javac --release 25 -cp "$bitwig_jar" -d "$classes" "$probe_dir/ProbeDefinition.java"
printf '%s\n' groovepool.probe.ProbeDefinition > "$services/com.bitwig.extension.ExtensionDefinition"
jar --create --file "$build_dir/GroovePoolAPIProbe.bwextension" -C "$classes" .
printf '%s\n' "$build_dir/GroovePoolAPIProbe.bwextension"
