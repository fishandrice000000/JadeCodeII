#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."

: "${OPENCODE_GO_API_KEY:?请显式设置 OPENCODE_GO_API_KEY 后再运行真实模型评估}"
exec mvn -B -Dtest=RealModelEvaluationTest test
