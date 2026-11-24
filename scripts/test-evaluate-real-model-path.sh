#!/usr/bin/env bash
set -euo pipefail

# 用替身 Maven 只检查入口解析和实际传参，不触发在线评估。
repo="$(cd "$(dirname "$0")/.." && pwd)"
entry="$repo/scripts/evaluate-real-model.sh"
temporary="$(mktemp -d)"
trap 'rm -rf "$temporary"' EXIT

mkdir -p "$temporary/bin" "$temporary/external"
fake_mvn="$temporary/bin/mvn"
cat > "$fake_mvn" <<'FAKE'
#!/usr/bin/env bash
printf '%s\n' "$@" > "$MVN_ARGS_FILE"
exit 0
FAKE
chmod +x "$fake_mvn"
export PATH="$temporary/bin:$PATH"
export MVN_ARGS_FILE="$temporary/mvn-args"
cp "$repo/local-service.example.json" "$temporary/external/service.json"

assert_argument() {
  local expected="$1"
  if ! grep -Fqx -- "-Djadecodeii.realModelConfig=$expected" "$MVN_ARGS_FILE"; then
    echo "未传入预期配置路径: $expected" >&2
    echo "实际参数:" >&2
    cat "$MVN_ARGS_FILE" >&2
    exit 1
  fi
}

(cd "$repo" && "$entry" local-service.example.json)
assert_argument "$repo/local-service.example.json"

(cd "$temporary/external" && "$entry" ./service.json)
assert_argument "$temporary/external/service.json"

(cd "$temporary" && "$entry" "$temporary/external/service.json")
assert_argument "$temporary/external/service.json"

echo "评估入口路径探针通过：仓库内相对路径、仓库外相对路径、绝对路径"
