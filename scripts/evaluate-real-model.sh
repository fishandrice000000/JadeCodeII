#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."

if [[ $# -ne 1 ]]; then
  echo "用法: scripts/evaluate-real-model.sh <service.json>" >&2
  exit 2
fi
config="$1"
if [[ ! -f "$config" ]]; then
  echo "在线评估配置不存在: $config" >&2
  exit 2
fi

exec mvn -B \
  -Dtest=RealModelEvaluationTest \
  -Djadecodeii.realModelEvaluation=true \
  -Djadecodeii.realModelConfig="$config" \
  test
