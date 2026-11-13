#!/usr/bin/env bash
# check-spa-routes.sh 的行为测试：只检查、--fix 补缺、--fix --prune 删除多余。
# 全部在临时副本上做，不修改仓库文件。
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
SCRIPT="$ROOT/scripts/check-spa-routes.sh"
ROUTER="$ROOT/jujin-agent-frontend/src/router/index.ts"
JAVA="$ROOT/jujin-agent-app/src/main/java/com/jujin/agent/web/handler/SpaFallbackHandler.java"
TMP="$(mktemp -d)"
trap 'rm -rf "$TMP"' EXIT
PASS=0

fail() {
    echo "❌ $1" >&2
    exit 1
}

fresh() { cp "$JAVA" "$TMP/SpaFallbackHandler.java"; }
remove_sector() {
    python3 - "$TMP/SpaFallbackHandler.java" <<'PY'
import sys
p = sys.argv[1]
s = open(p).read().replace('"/sector", ', '', 1)
open(p, 'w').write(s)
PY
}
add_legacy() {
    python3 - "$TMP/SpaFallbackHandler.java" <<'PY'
import sys
p = sys.argv[1]
s = open(p).read().replace('"/settings"', '"/settings", "/legacy"', 1)
open(p, 'w').write(s)
PY
}
check_ok() {
    bash "$SCRIPT" "$ROUTER" "$TMP/SpaFallbackHandler.java" >/dev/null \
        || fail "$1"
    PASS=$((PASS + 1))
}

# 1) 干净副本：默认检查通过
fresh
check_ok "干净副本应通过"

# 2) 漏路由：--fix 补齐
fresh
remove_sector
bash "$SCRIPT" --fix "$ROUTER" "$TMP/SpaFallbackHandler.java" >/dev/null \
    || fail "--fix 应补齐 /sector"
grep -q '"/sector"' "$TMP/SpaFallbackHandler.java" || fail "/sector 未写入"
check_ok "--fix 后应通过"
rm -f "$TMP/SpaFallbackHandler.java"

# 3) 多余路由：--fix 不删除，必须失败
fresh
add_legacy
if bash "$SCRIPT" --fix "$ROUTER" "$TMP/SpaFallbackHandler.java" >/dev/null 2>&1; then
    fail "--fix 不应自动删除 /legacy"
fi
grep -q '"/legacy"' "$TMP/SpaFallbackHandler.java" || fail "/legacy 不应被改动"
PASS=$((PASS + 1))

# 4) 多余路由：--fix --prune 删除
bash "$SCRIPT" --fix --prune "$ROUTER" "$TMP/SpaFallbackHandler.java" >/dev/null \
    || fail "--fix --prune 应成功"
! grep -q '"/legacy"' "$TMP/SpaFallbackHandler.java" || fail "/legacy 应被删除"
check_ok "--fix --prune 后应通过"

# 5) 同时漏路由 + 多路由：一次修复两边
fresh
remove_sector
add_legacy
bash "$SCRIPT" --fix --prune "$ROUTER" "$TMP/SpaFallbackHandler.java" >/dev/null \
    || fail "--fix --prune 应同时补缺和删除"
grep -q '"/sector"' "$TMP/SpaFallbackHandler.java" || fail "/sector 应补回"
! grep -q '"/legacy"' "$TMP/SpaFallbackHandler.java" || fail "/legacy 应删除"
check_ok "同时补缺/删除后应通过"

# 6) --prune 不能单独使用
set +e
bash "$SCRIPT" --prune "$ROUTER" "$TMP/SpaFallbackHandler.java" >/dev/null 2>&1
code=$?
set -e
[ "$code" -eq 2 ] || fail "--prune 单独使用应 exit 2，实际 $code"
PASS=$((PASS + 1))

echo "✅ check-spa-routes 用例通过（$PASS 条）"
