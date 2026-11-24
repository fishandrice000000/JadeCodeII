#!/usr/bin/env bash
set -euo pipefail

if [[ $# -ne 1 ]]; then
  echo "用法: scripts/evaluate-real-model.sh <service.json>" >&2
  exit 2
fi

# 先按调用者当前目录校验并解析路径，再切换到仓库根目录，
# 避免仓库外传入的相对路径因工作目录变化而误报不存在。
config="$1"
if [[ ! -f "$config" ]]; then
  echo "在线评估配置不存在: $config" >&2
  exit 2
fi
config_dir="$(cd "$(dirname "$config")" && pwd)"
config="$config_dir/$(basename "$config")"

cd "$(dirname "$0")/.."

exec mvn -B \
  -Dtest=RealModelEvaluationTest \
  -Djadecodeii.realModelEvaluation=true \
  -Djadecodeii.realModelConfig="$config" \
  test
