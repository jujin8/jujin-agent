#!/bin/bash
# 真实语料复测的触发检查：够不够"十几条长会话"。
# 只看、不导出、不改数据；到触发线后打印下一步命令。
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
THRESHOLD="${THRESHOLD:-12}"
MIN_MSGS="${MIN_MSGS:-8}"
MIN_CHARS="${MIN_CHARS:-5000}"

LIST="$(python3 "$ROOT/scripts/export-session-fixture.py" \
    --list --min-messages "$MIN_MSGS" --min-chars "$MIN_CHARS")"
COUNT="$(printf '%s\n' "$LIST" | grep -c '^✅' || true)"

printf '%s\n' "$LIST"
echo "---"
echo "合格真实长会话：$COUNT / 触发线：$THRESHOLD（每条 ≥$MIN_MSGS 条消息、≥$MIN_CHARS 字符）"

if [ "$COUNT" -lt "$THRESHOLD" ]; then
  echo "未到触发线：继续正常使用攒会话，不要伪造语料。"
  exit 0
fi

cat <<'NEXT'
已到触发线。按顺序跑：
  1) python3 scripts/export-session-fixture.py \
       --out jujin-agent-harness/src/test/resources/eval/context-recall/real
  2) 逐条人工确认 facts（脚本自动挑的只是候选；结论依赖的数字才算）
  3) mvn -o -pl jujin-agent-harness -am test -Dtest=ContextRecallEvalTest
     P1 跨轮摘要需真模型：追加 -Djj.eval.digest=true，
     并导出 LLM_API_KEY / LLM_BASE_URL / LLM_FAST_MODEL
  4) 记忆真实语料：≥20 条有机记忆 + ≥10 个真实提问后再做检索/rerank 复测
NEXT
