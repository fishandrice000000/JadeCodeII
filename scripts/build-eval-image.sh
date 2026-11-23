#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
docker build -f scripts/Dockerfile.eval-python -t jadecodeii-eval-python:dev .
