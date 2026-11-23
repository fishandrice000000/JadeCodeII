#!/usr/bin/env bash
set -euo pipefail

cd "$(dirname "$0")/.."

state_dir="/tmp/jadecodeii-playwright-state"
workspace="/tmp/jadecodeii-playwright-workspace"
config="target/playwright-real-config.json"
script_file="$(pwd)/web-tests/fixtures/real-service-script.json"

rm -rf "${state_dir}" "${workspace}"
mkdir -p "${state_dir}" "${workspace}" target

cat > "${config}" <<JSON
{
  "stateDirectory": "${state_dir}",
  "port": 34570,
  "model": {
    "type": "scripted",
    "scriptFile": "${script_file}"
  },
  "defaultSandboxImage": "jadecodeii-sandbox:dev",
  "workspaces": {
    "${workspace}": {
      "image": "jadecodeii-sandbox:dev",
      "cacheMounts": [],
      "preapprovedShellCommands": []
    }
  }
}
JSON

mvn -q -DskipTests test-compile dependency:build-classpath -Dmdep.outputFile=target/test-classpath.txt
classpath="target/classes:$(cat target/test-classpath.txt)"
exec java -cp "${classpath}" com.jadecode.app.LocalServiceMain "${config}"
