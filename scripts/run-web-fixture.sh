#!/usr/bin/env bash
set -euo pipefail

cd "$(dirname "$0")/.."

port="${1:-34567}"
control_port="${2:-34568}"

mvn -q -DskipTests test-compile dependency:build-classpath -Dmdep.outputFile=target/test-classpath.txt
classpath="target/classes:target/test-classes:$(cat target/test-classpath.txt)"
exec java -cp "${classpath}" com.jadecode.app.web.fixture.WebUiFixtureServer "${port}" "${control_port}"
