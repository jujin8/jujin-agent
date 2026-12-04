#!/usr/bin/env bash
set -euo pipefail

# 恢复后的服务冒烟；不启动/停止服务，只检查已启动实例。
#
# 必填：
#   JJ_SMOKE_BASE_URL  例如 https://agent.example.com
# 可选：
#   JJ_SMOKE_TOKEN     带鉴权时检查 /api/scheduler
#   JJ_SMOKE_TIMEOUT   默认 10 秒

BASE="${JJ_SMOKE_BASE_URL:-}"
if [ -z "$BASE" ]; then
  echo "需要 JJ_SMOKE_BASE_URL" >&2
  exit 2
fi
BASE="${BASE%/}"
TIMEOUT="${JJ_SMOKE_TIMEOUT:-10}"

if ! command -v curl >/dev/null 2>&1; then
  echo "需要 curl" >&2
  exit 2
fi
if ! command -v python3 >/dev/null 2>&1; then
  echo "需要 python3" >&2
  exit 2
fi

echo "[restore-smoke] healthz $BASE"
health=$(curl -fsS --max-time "$TIMEOUT" "$BASE/healthz")
python3 -c 'import json,sys; x=json.loads(sys.argv[1]); assert x.get("status")=="ok", x' \
  "$health"

if [ -n "${JJ_SMOKE_TOKEN:-}" ]; then
  echo "[restore-smoke] authenticated scheduler $BASE"
  scheduler=$(curl -fsS --max-time "$TIMEOUT" \
    -H "Authorization: Bearer $JJ_SMOKE_TOKEN" "$BASE/api/scheduler")
  python3 -c '
import json,sys
x=json.loads(sys.argv[1])
assert x.get("leader") is True, x
assert x.get("mode") == "auto", x
assert x.get("tasks"), x
assert "recentRuns" in x, x
' "$scheduler"
fi

echo "[restore-smoke] OK"
