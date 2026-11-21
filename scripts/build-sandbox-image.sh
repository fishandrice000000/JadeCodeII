#!/usr/bin/env bash
# 构建模块 03 验收使用的两个镜像。
# jadecodeii-sandbox:dev 是项目选定的执行镜像，含 Worker、Shell 与网络工具；
# jadecodeii-gatekeeper:dev 是 Harness 固定的可信代理镜像，只含 Worker 二进制。
set -euo pipefail
cd "$(dirname "$0")/.."
docker build -f worker/Dockerfile -t jadecodeii-sandbox:dev worker/
docker build -f worker/Dockerfile.proxy -t jadecodeii-gatekeeper:dev worker/
