#!/bin/bash
# 真实语料复测的触发检查：够不够"十几条长会话"。
# 只检查、不导出、不改数据；到触发线后打印下一步命令。
#
# 退出码（给人和脚本都看得懂）：
#   0 = 已到触发线，可以开始复测
#   1 = 未到触发线（不是错误，继续攒会话）
#   2 = 检查本身失败（缺 python3 / 导出脚本报错 / 参数非法 / 输出无法解析）
set -uo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
THRESHOLD="${THRESHOLD:-12}"
MIN_MSGS="${MIN_MSGS:-8}"
MIN_CHARS="${MIN_CHARS:-5000}"

die() {
  echo "ERROR: $*" >&2
  echo "结论：检查失败（退出码 2）。" >&2
  exit 2
}

for v in THRESHOLD MIN_MSGS MIN_CHARS; do
  val="${!v}"
  [[ "$val" =~ ^[0-9]+$ ]] || die "$v 必须是非负整数（当前：'$val'）"
done

command -v python3 >/dev/null 2>&1 || die "找不到 python3"
[ -f "$ROOT/scripts/export-session-fixture.py" ] \
  || die "找不到导出脚本：$ROOT/scripts/export-session-fixture.py"

LIST="$(python3 "$ROOT/scripts/export-session-fixture.py" \
    --list --min-messages "$MIN_MSGS" --min-chars "$MIN_CHARS" 2>&1)" \
  || die "导出脚本执行失败：$LIST"

echo "会话清单（✅ = 达到单条门槛：≥$MIN_MSGS 条消息、≥$MIN_CHARS 字符）："
printf '%s\n' "$LIST"
echo "---"

COUNT="$(printf '%s\n' "$LIST" | grep -c '^✅' || true)"
[[ "$COUNT" =~ ^[0-9]+$ ]] || die "无法从输出里解析会话数量（格式可能变了）"

echo "合格真实长会话：$COUNT / 触发线：$THRESHOLD（每条 ≥$MIN_MSGS 条消息、≥$MIN_CHARS 字符）"

if [ "$COUNT" -lt "$THRESHOLD" ]; then
  echo "结论：未到触发线（还差 $((THRESHOLD - COUNT)) 条）；退出码 1。继续正常使用攒会话，不要伪造语料。"
  exit 1
fi

echo "结论：已到触发线；退出码 0。按顺序跑："
cat <<'NEXT'
  1) python3 scripts/export-session-fixture.py \
       --out jujin-agent-harness/src/test/resources/eval/context-recall/real
  2) 逐条人工确认 facts（脚本自动挑的只是候选；结论依赖的数字才算）
  3) mvn -o -pl jujin-agent-harness -am test -Dtest=ContextRecallEvalTest
     P1 跨轮摘要需真模型：追加 -Djj.eval.digest=true，
     并导出 LLM_API_KEY / LLM_BASE_URL / LLM_FAST_MODEL
  4) 记忆真实语料：≥20 条有机记忆 + ≥10 个真实提问后再做检索/rerank 复测
NEXT
exit 0
