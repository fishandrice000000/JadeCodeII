#!/bin/sh
set -eu

version=/opt/jadecodeii-benchmark/pytest-version.py
destination=/workspace/src/_pytest/_version.py
if [ -f "$version" ] && [ -w /workspace/src/_pytest ] && [ ! -e "$destination" ]; then
    cp "$version" "$destination"
fi

extensions=/opt/jadecodeii-benchmark/sklearn-extensions.tar
if [ -f "$extensions" ] && [ -d /workspace/sklearn ]; then
    tar -xf "$extensions" --skip-old-files --no-same-owner -C /workspace
fi

exec /usr/local/bin/jadecode-worker.bin "$@"
