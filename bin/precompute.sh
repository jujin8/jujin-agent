#!/bin/bash
# jujin-agent 预计算因子重算（MERGE 幂等覆盖）— 覆盖历史因子供回测/评分使用
# Usage: bin/precompute.sh [FROM] [TO]  默认 2022-10-01 → 今天
set -e

APP_DIR="$(cd "$(dirname "$0")/.." && pwd)"
FROM="${1:-2022-10-01}"
TO="${2:-$(date +%F)}"
PORT="${PORT:-8080}"

[ "$(curl -s -m 2 -o /dev/null -w "%{http_code}" "http://localhost:$PORT/healthz" 2>/dev/null)" = "200" ] \
    || { echo "ERROR: backend not running on :$PORT (bin/backend.sh start)"; exit 1; }

echo "==> POST /api/precompute/factor?from=$FROM&to=$TO"
curl -s -X POST "http://localhost:$PORT/api/precompute/factor?from=$FROM&to=$TO" | python3 -m json.tool

echo "==> 轮询进度（每 15s）..."
while true; do
    sleep 15
    s=$(curl -s "http://localhost:$PORT/api/precompute/status")
    echo "$s" | python3 -c "
import json, sys
d = json.load(sys.stdin)
p = d.get('progressPct', 0)
phase = d.get('phase', '')
print(f\"  phase={phase} {p}%  (running)\" if d.get('running') else print('  DONE'))
sys.exit(0 if d.get('running') else 1)
" && continue || break
done
echo "==> 预计算完成"
