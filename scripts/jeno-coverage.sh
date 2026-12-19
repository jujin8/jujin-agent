#!/usr/bin/env bash
# scripts/jeno-coverage.sh — Jeno 原生覆盖率调度 + aggregate supplement + 自定义门禁。
#
# 分模块报告生成与 agent/CLI 调用由原生 `jeno coverage --skip-tests` 负责：
#   各测试模块 jeno.toml 的 [coverage] 声明 agent / cli / report 目录
#   （JaCoCo 0.8.16，位于 tools/jacoco/），测试期由 [test].jvmArgs 挂 agent
#   生成 target/jacoco.exec，`jeno coverage --skip-tests` 产出并解析 XML/CSV/HTML。
# 本脚本保留两件原生命令不负责的事：
#   1. 合并全部模块 exec -> target/coverage/merged.exec，为 AGGREGATE_SUPPLEMENT
#      的 engine 模块重新生成 aggregate supplement 报告（target/site/jacoco）；
#   2. 调用 scripts/check-coverage.py 执行 20 个关键模块各自的覆盖率门槛。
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
    -h|--help) sed -n '2,16p' "$0" | sed 's/^# \{0,1\}//'; exit 0 ;;
    *) echo "未知参数: $arg" >&2; exit 2 ;;
  esac
done

JENO="${JENO:-$HOME/.jeno/bin/jeno}"
if [ ! -x "$JENO" ] && [ -f "$JENO.cmd" ]; then JENO="$JENO.cmd"; fi
[ -x "$JENO" ] || { echo "未找到 jeno（${JENO}）；设置 JENO 指向可执行文件" >&2; exit 1; }

JACOCO_CLI="$ROOT/tools/jacoco/org.jacoco.cli-0.8.16-nodeps.jar"
JACOCO_AGENT="$ROOT/tools/jacoco/org.jacoco.agent-0.8.16-runtime.jar"
[ -f "$JACOCO_CLI" ] || { echo "缺少 $JACOCO_CLI" >&2; exit 1; }
[ -f "$JACOCO_AGENT" ] || { echo "缺少 $JACOCO_AGENT" >&2; exit 1; }

if [ "$SKIP_TESTS" = 0 ]; then
  bash "$ROOT/scripts/build-jeno.sh" --test
fi

# 清掉旧的报告，避免 Maven/上一次运行留下的 CSV 被 check-coverage.py 误读。
find jujin-* -type d -path '*/target/site/jacoco' -prune -exec rm -rf {} + 2>/dev/null || true
rm -rf jujin-local/local-app/target/site/jacoco-aggregate target/coverage
mkdir -p target/coverage

COVERAGE_MODULES=()
while IFS= read -r config; do
  [ -n "$config" ] || continue
  module="${config%/jeno.toml}"
  if [ ! -f "$module/target/jacoco.exec" ]; then
    echo "❌ 缺少 $module/target/jacoco.exec；请先跑 bash scripts/build-jeno.sh --test" >&2
    exit 1
  fi
  COVERAGE_MODULES+=("$module")
done < <(grep -rl '^\[coverage\]' --include='jeno.toml' jujin-* | LC_ALL=C sort)

if [ "${#COVERAGE_MODULES[@]}" -eq 0 ]; then
  echo "❌ 未找到带 [coverage] 配置的模块" >&2
  exit 1
fi

echo "▶ 原生 jeno coverage 生成分模块报告（${#COVERAGE_MODULES[@]} 个模块）"
EXECS=()
for module in "${COVERAGE_MODULES[@]}"; do
  ( cd "$ROOT/$module" && "$JENO" coverage --skip-tests )
  EXECS+=("$module/target/jacoco.exec")
done

# 合并全部 exec，供 engine 模块的 aggregate supplement（与 Maven report-aggregate 对齐）。
MERGED="target/coverage/merged.exec"
echo "▶ 合并 exec → $MERGED"
java -jar "$JACOCO_CLI" merge "${EXECS[@]}" --destfile "$MERGED" >/dev/null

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
