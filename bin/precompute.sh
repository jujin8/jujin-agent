#!/bin/bash
# jujin-agent 预计算因子重算（MERGE 幂等覆盖）— 覆盖历史因子供回测/评分使用
# Usage: bin/precompute.sh [FROM] [TO]  默认 2022-10-01 → 今天
set -euo pipefail

APP_DIR="$(cd "$(dirname "$0")/.." && pwd)"
FROM="${1:-2022-10-01}"
TO="${2:-$(date +%F)}"
PORT="${PORT:-8080}"

[ "$(curl -s -m 2 -o /dev/null -w "%{http_code}" "http://localhost:$PORT/healthz" 2>/dev/null)" = "200" ] \
    || { echo "ERROR: backend not running on :$PORT (bin/jujin.sh start)"; exit 1; }

echo "==> POST /api/precompute/factor?from=$FROM&to=$TO"
curl -fsS -X POST "http://localhost:$PORT/api/precompute/factor?from=$FROM&to=$TO" | python3 -m json.tool

echo "==> 轮询进度（每 15s）..."
while true; do
    sleep 15
    s=$(curl -fsS "http://localhost:$PORT/api/precompute/status") || {
        echo "ERROR: 查询预计算状态失败" >&2
        exit 1
    }
    rc=0
    echo "$s" | python3 -c "
import json, sys
try:
    d = json.load(sys.stdin)
except Exception as e:
    print(f'  invalid status response: {e}', file=sys.stderr)
    sys.exit(2)
p = d.get('progressPct', 0)
phase = d.get('phase', '')
print(f\"  phase={phase} {p}%  (running)\" if d.get('running') else print('  DONE'))
sys.exit(0 if d.get('running') else 1)
" || rc=$?
    case "$rc" in
        0) continue ;;
        1) break ;;
        *) echo "ERROR: 无法解析预计算状态响应" >&2; exit "$rc" ;;
    esac
done
echo "==> 预计算完成"
