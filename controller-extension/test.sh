#!/bin/sh
set -eu

extension_dir=$(CDPATH='' cd -- "$(dirname -- "$0")" && pwd)
bitwig_app=${BITWIG_APP:-'/Applications/Bitwig Studio.app'}
api="$bitwig_app/Contents/Java/bitwig.jar"
classes="$extension_dir/build/tests"

mkdir -p "$classes"
javac --release 25 -cp "$api" -d "$classes" \
    "$extension_dir/src/LauncherEditing.java" "$extension_dir/tests/LauncherEditingTest.java"
java -cp "$classes:$api" groovepool.LauncherEditingTest "$@"
