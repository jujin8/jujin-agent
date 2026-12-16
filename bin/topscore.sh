#!/bin/bash
# jujin-agent 今日批量评分 + 各策略选股 TOP10
# Usage: bin/topscore.sh [strategy] [mode]
#   strategy: aigu|value|momentum|garp|all(默认)
#   mode（仅 aigu）: current(默认)；base/nhb 等旧门控模式已移除，仅保留现行门控
set -e

APP_DIR="$(cd "$(dirname "$0")/.." && pwd)"
PORT="${PORT:-8080}"
STRATEGY="${1:-all}"
MODE="${2:-current}"
if [ "$MODE" != "current" ]; then
    echo "ERROR: 门控模式 '$MODE' 已移除（只保留现行门控 current）" >&2
    exit 2
fi

[ "$(curl -s -m 2 -o /dev/null -w "%{http_code}" "http://localhost:$PORT/healthz" 2>/dev/null)" = "200" ] \
    || { echo "ERROR: backend not running on :$PORT (bin/jujin.sh start)"; exit 1; }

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

# aigu：把"实际买入条件"（五条件合取）并入选股。
# 先给实际可买清单（形态全过），再给分数排名并逐条标注被哪道闸拦下——
# 只给分数不给理由的名单不可行动。
show_aigu() {
    local mode="${1:-current}"
    echo "===== aigu 实际可买清单（模式: ${mode}）====="
    curl -s "http://localhost:$PORT/api/selection/aigu?limit=10&mode=$mode" | python3 -c "
import json, sys
d = json.load(sys.stdin)
ts = d.get('timingScore'); dd = d.get('drawdown60d')
print('  门槛 %.0f（%s）| 市场上下文 %s 择时分 %s 基准60日回撤 %s' % (
    d.get('gate', 50), '弱势区' if d.get('weakZone') else '常态',
    d.get('contextDate') or '-',
    ('%.1f' % ts) if ts is not None else '-',
    ('%.1f%%' % (dd * 100)) if dd is not None else '-'))
print('  候选池 %d 只 → 通过 %d 只' % (d.get('considered', 0), d.get('passed', 0)))
sel = d.get('selected') or []
if not sel:
    print('  （今日无标的满足形态条件 → 自然空仓）')
for i, x in enumerate(sel, 1):
    print('  %2d. %s %-8s aigu=%.1f 逆击=%.0f 空头=%.0f 阶段=%.0f 基本=%.0f 基座=%.0f 阴出=%.0f 阳现=%.0f' % (
        i, x['code'], x['name'], x.get('aiguScore', 0), x.get('counterStrike', 0),
        x.get('bearStrike', 0), x.get('roadmapStage', 0), x.get('fundamentalScore', 0),
        x.get('aiguBase', 0), x.get('aiguBear', 0), x.get('aiguStrike', 0)))
"
    echo "===== aigu TOP10（综合分排名 + 形态判定，模式: ${mode}）====="
    curl -s "http://localhost:$PORT/api/batch/scores?topN=10&strategy=aigu" | python3 -c "
import json, sys
d = json.load(sys.stdin)
print('  （门槛 %.0f）' % d.get('aiguGate', 50))
for i, x in enumerate(d.get('scores', []), 1):
    fail = x.get('aiguFail') or []
    mark = '✓ 形态通过' if x.get('aiguPattern') else ('✗ ' + '/'.join(fail))
    print('  %2d. %s %-8s aigu=%.1f 逆击=%.0f 空头=%.0f 阶段=%.0f 基本=%.0f  %s' % (
        i, x['code'], x['name'], x.get('aiguScore', 0), x.get('counterStrike', 0),
        x.get('bearStrike', 0), x.get('roadmapStage', 0), x.get('fundamentalScore', 0), mark))
"
}

case "$STRATEGY" in
    all) show_aigu "$MODE"; for s in value momentum garp; do show "$s"; done ;;
    aigu) show_aigu "$MODE" ;;
    value|momentum|garp) show "$STRATEGY" ;;
    *) echo "Unknown strategy: $STRATEGY (aigu|value|momentum|garp|all)"; exit 1 ;;
esac
