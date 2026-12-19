#!/usr/bin/env bash
# scripts/jeno-coverage.sh — Jeno 构建的 JaCoCo 覆盖率报告与关键模块门禁。
#
# 各模块 jeno.toml 的 [test].jvmArgs 会把 tools/jacoco 的 agent 挂到测试 fork，
# 写 target/jacoco.exec；本脚本生成与原 Maven coverage profile 兼容的报告：
#   - 每个模块：target/site/jacoco/jacoco.{xml,csv} + html
#   - 对 AGGREGATE_SUPPLEMENT 的 engine 模块：用所有模块 exec 合并后的报告覆盖自身报告
#   - 最后调用 scripts/check-coverage.py 执行关键模块最低覆盖率门槛
#
# 用法：
#   bash scripts/jeno-coverage.sh               # 先跑 build-jeno --test，再出报告/门禁
#   bash scripts/jeno-coverage.sh --skip-tests  # 复用已有 target/jacoco.exec
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"

SKIP_TESTS=0
for arg in "$@"; do
  case "$arg" in
    --skip-tests) SKIP_TESTS=1 ;;
    -h|--help) sed -n '2,14p' "$0" | sed 's/^# \{0,1\}//'; exit 0 ;;
    *) echo "未知参数: $arg" >&2; exit 2 ;;
  esac
done

JACOCO_CLI="$ROOT/tools/jacoco/org.jacoco.cli-0.8.16-nodeps.jar"
JACOCO_AGENT="$ROOT/tools/jacoco/org.jacoco.agent-0.8.16-runtime.jar"
[ -f "$JACOCO_CLI" ] || { echo "缺少 $JACOCO_CLI" >&2; exit 1; }
[ -f "$JACOCO_AGENT" ] || { echo "缺少 $JACOCO_AGENT" >&2; exit 1; }

if [ "$SKIP_TESTS" = 0 ]; then
  bash "$ROOT/scripts/build-jeno.sh" --test
fi

# 清掉旧的 JaCoCo 报告，避免 Maven/上一次运行留下的 CSV 被 check-coverage.py 误读。
find jujin-* -type d -path '*/target/site/jacoco' -prune -exec rm -rf {} + 2>/dev/null || true
rm -rf jujin-local/local-app/target/site/jacoco-aggregate target/coverage
mkdir -p target/coverage

EXECS=()
while IFS= read -r f; do
  EXECS+=("$f")
done < <(find jujin-* -type f -path '*/target/jacoco.exec' | LC_ALL=C sort)

if [ "${#EXECS[@]}" -eq 0 ]; then
  echo "❌ 未找到任何 target/jacoco.exec；请先跑 bash scripts/build-jeno.sh --test" >&2
  exit 1
fi

report() {
  local exec_file="$1" module="$2" out_dir="$3"
  mkdir -p "$out_dir"
  java -jar "$JACOCO_CLI" report "$exec_file" \
    --classfiles "$module/target/classes" \
    --sourcefiles "$module/src/main/java" \
    --encoding UTF-8 \
    --xml "$out_dir/jacoco.xml" \
    --csv "$out_dir/jacoco.csv" \
    --html "$out_dir/html" >/dev/null
}

echo "▶ 生成分模块 JaCoCo 报告（${#EXECS[@]} 个 exec）"
for exec_file in "${EXECS[@]}"; do
  module="${exec_file%/target/jacoco.exec}"
  [ -d "$module/target/classes" ] || continue
  [ -d "$module/src/main/java" ] || continue
  report "$exec_file" "$module" "$module/target/site/jacoco"
done

# 合并全部 exec，供 engine 模块的 aggregate supplement（与 Maven report-aggregate 对齐）。
MERGED="target/coverage/merged.exec"
echo "▶ 合并 exec → $MERGED"
java -jar "$JACOCO_CLI" merge "${EXECS[@]}" --destfile "$MERGED" >/dev/null

SUPPLEMENT=()
while IFS= read -r item; do
  [ -n "$item" ] && SUPPLEMENT+=("$item")
done < <(python3 - <<'PY'
import re
text=open('scripts/check-coverage.py', encoding='utf-8').read()
m=re.search(r'AGGREGATE_SUPPLEMENT\s*=\s*\{(.*?)\}', text, re.S)
if not m: raise SystemExit('AGGREGATE_SUPPLEMENT not found')
for item in re.findall(r"'([^']+)'", m.group(1)):
    print(item)
PY
)

echo "▶ 生成 aggregate supplement 报告（${#SUPPLEMENT[@]} 个 engine 模块）"
for module in "${SUPPLEMENT[@]}"; do
  [ -d "$module/target/classes" ] || continue
  [ -d "$module/src/main/java" ] || continue
  report "$MERGED" "$module" "$module/target/site/jacoco"
done

python3 scripts/check-coverage.py
echo "✅ Jeno 覆盖率报告与门禁通过"
