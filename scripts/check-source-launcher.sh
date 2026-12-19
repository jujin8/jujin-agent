#!/bin/bash
# 源码/uber-jar 启动路径 smoke：全新 JJ_HOME + 仅放 bin/jujin-agent.jar，
# 断言 bin/jujin-agent.sh start 能起来且 LayoutMigration 不会搬走正在运行的 jar。
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
JAR="$ROOT/jujin-local/local-app/target/jujin-agent.jar"
START="$ROOT/bin/jujin-agent.sh"
[ -f "$JAR" ] || { echo "ERROR: 缺少 ${JAR}（先构建 local-app uber-jar）" >&2; exit 1; }

TMP="$(mktemp -d "${TMPDIR:-/tmp}/jujin-source-check.XXXXXX")"
export JJ_HOME="$TMP/home"
unset JJ_DATA PORT
mkdir -p "$JJ_HOME/bin"
cp "$JAR" "$JJ_HOME/bin/jujin-agent.jar"

cleanup() {
    "$START" stop >/dev/null 2>&1 || true
    rm -rf "$TMP"
}
trap cleanup EXIT
fail() { echo "ERROR: $*" >&2; exit 1; }

"$START" start 0 >"$TMP/start.log" 2>&1 || { cat "$TMP/start.log" >&2; fail "启动失败"; }
cat "$TMP/start.log"
PORT="$(cat "$JJ_HOME/runtime/agent.port" 2>/dev/null || true)"
[ -n "$PORT" ] || fail "没有生成 runtime/agent.port"
[ "$(curl -s -o /dev/null -w '%{http_code}' "http://127.0.0.1:$PORT/healthz")" = "200" ] \
    || fail "/healthz 不是 200"
[ -f "$JJ_HOME/bin/jujin-agent.jar" ] || fail "正在运行的 jar 被 LayoutMigration 搬走了"
if find "$JJ_HOME/bin/versions" -name 'jujin-agent.jar' -print -quit 2>/dev/null | grep -q .; then
    fail "LayoutMigration 仍然把当前运行的 jar 搬进了 versions/"
fi
"$START" stop >/dev/null
echo "✅ source launcher smoke 通过（JJ_HOME=${JJ_HOME}）"
