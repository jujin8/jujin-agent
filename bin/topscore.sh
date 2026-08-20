#!/bin/bash
# jujin-agent 今日批量评分 + 各策略选股 TOP10
# Usage: bin/topscore.sh [strategy]   strategy=aigu|value|momentum|garp|all(默认)
set -e

APP_DIR="$(cd "$(dirname "$0")/.." && pwd)"
PORT="${PORT:-8080}"
STRATEGY="${1:-all}"

[ "$(curl -s -m 2 -o /dev/null -w "%{http_code}" "http://localhost:$PORT/healthz" 2>/dev/null)" = "200" ] \
    || { echo "ERROR: backend not running on :$PORT (bin/backend.sh start)"; exit 1; }

echo "==> POST /api/batch/run（今日全量评分）"
curl -s -X POST "http://localhost:$PORT/api/batch/run" | python3 -c "
import json, sys
d = json.load(sys.stdin)
print('  date=%s status=%s totalScored=%s' % (d.get('date'), d.get('status'), d.get('totalScored')))
"

show() {
    local s="$1"
    echo "===== $s TOP10 ====="
    curl -s "http://localhost:$PORT/api/batch/scores?topN=10&strategy=$s" | python3 -c "
import json, sys
d = json.load(sys.stdin)
st = d.get('strategy', '?')
for x in d.get('scores', []):
    print('  %s %-8s %s=%.1f  mom=%.1f val=%.1f garp=%.1f roadmap=%.0f' % (
        x['code'], x['name'], st, x.get(st + 'Score', 0),
        x.get('momentumScore', 0), x.get('valueScore', 0),
        x.get('garpScore', 0), x.get('roadmapStage', 0)))
"
}

case "$STRATEGY" in
    all) for s in aigu value momentum garp; do show "$s"; done ;;
    aigu|value|momentum|garp) show "$STRATEGY" ;;
    *) echo "Unknown strategy: $STRATEGY (aigu|value|momentum|garp|all)"; exit 1 ;;
esac