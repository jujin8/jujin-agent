#!/usr/bin/env bash
# 重新生成 local OpenAPI 快照（docs/openapi.json）、同步 contracts/local-app.openapi.json，
# 并（有 npm 时）重新生成前端类型 src/api/generated.ts。
# 用法：bash scripts/gen-local-openapi.sh
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
MAVEN="${MAVEN:-mvn}"
cd "$ROOT"

"$MAVEN" -o -B -ntp -pl jujin-local/local-http -am \
    -DskipFrontend=true -Dtest=OpenApiSnapshotTest -Djujin.openapi.update=true \
    -Dsurefire.failIfNoSpecifiedTests=false test

cp docs/openapi.json contracts/local-app.openapi.json

if [ -f jujin-webui/package.json ] && command -v npm >/dev/null 2>&1; then
    (cd jujin-webui && npm run gen:api)
fi

python3 scripts/check-contracts.py
