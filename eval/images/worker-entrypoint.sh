#!/bin/sh
set -eu

version=/opt/jadecodeii-benchmark/pytest-version.py
destination=/workspace/src/_pytest/_version.py
# 让补丁归档与验收副本读取 Workspace 源文件，避免生成容器用户的字节码文件。
export PYTHONDONTWRITEBYTECODE=1
if [ -f "$version" ]; then
    if [ -w /workspace/src/_pytest ] && [ ! -e "$destination" ]; then
        cp "$version" "$destination"
    fi
fi

exec /usr/local/bin/jadecode-worker "$@"
