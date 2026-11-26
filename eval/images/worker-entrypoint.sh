#!/bin/sh
set -eu

version=/opt/jadecodeii-benchmark/pytest-version.py
destination=/workspace/src/_pytest/_version.py
if [ -f "$version" ] && [ -w /workspace/src/_pytest ] && [ ! -e "$destination" ]; then
    cp "$version" "$destination"
fi

exec /usr/local/bin/jadecode-worker.bin "$@"
