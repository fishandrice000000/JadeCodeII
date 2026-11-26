#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/../.."

build_swe_image() {
  local official_image=$1
  local digest=$2
  local worker_image=$3
  local sklearn_base=${4:-}
  local pinned="$official_image@$digest"
  if ! docker image inspect "$pinned" >/dev/null 2>&1; then
    docker pull "$pinned"
  fi
  docker tag "$pinned" "$official_image:latest"
  docker build -f eval/images/Dockerfile.swebench \
    --build-arg "SWE_IMAGE=$pinned" --build-arg "SKLEARN_BASE=$sklearn_base" \
    -t "$worker_image" .
}

if ! docker image inspect jadecodeii-sandbox:dev jadecodeii-gatekeeper:dev >/dev/null 2>&1; then
  scripts/build-sandbox-image.sh
fi
if ! docker image inspect jadecodeii-eval-python:dev >/dev/null 2>&1; then
  scripts/build-eval-image.sh
fi

build_swe_image swebench/sweb.eval.x86_64.scikit-learn_1776_scikit-learn-13142 \
  sha256:4c8ca46bcd30baef533c24ebbabe64158d2936e563be493b8a3224da52d17c84 \
  jadecodeii-benchmark-scikit-learn-13142:local 1c8668b0a021832386470ddf740d834e02c66f69
build_swe_image swebench/sweb.eval.x86_64.sphinx-doc_1776_sphinx-10673 \
  sha256:4654890cc32945f5021445040ad6f2efd3b651f1c9efe679021d3b3da5375eb0 \
  jadecodeii-benchmark-sphinx-10673:local
build_swe_image swebench/sweb.eval.x86_64.sympy_1776_sympy-17630 \
  sha256:9b839af473048e347a0f435e920bfa5206e588b59a5187bef826352ac05ae73a \
  jadecodeii-benchmark-sympy-17630:local
docker build -f eval/images/Dockerfile.python -t jadecodeii-benchmark-inventory:local .
