#!/bin/sh
set -eu

version=/opt/jadecodeii-benchmark/pytest-version.py
destination=/workspace/src/_pytest/_version.py
if [ -f "$version" ]; then
    # 让验收副本读取源文件，pytest 不生成归容器用户所有的重写字节码。
    export PYTHONDONTWRITEBYTECODE=1
    if [ -w /workspace/src/_pytest ] && [ ! -e "$destination" ]; then
        cp "$version" "$destination"
    fi
fi

exec /usr/local/bin/jadecode-worker "$@"
