#!/usr/bin/env bash
# 构建模块 03 验收使用的沙箱 Worker 镜像。
# 镜像标识固定为 jadecodeii-sandbox:dev，测试与运行配置以该标识选择执行镜像。
set -euo pipefail
cd "$(dirname "$0")/.."
docker build -f worker/Dockerfile -t jadecodeii-sandbox:dev worker/
