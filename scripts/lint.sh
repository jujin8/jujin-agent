#!/usr/bin/env bash
# scripts/lint.sh — 与 Maven verify 对齐的全仓库静态门禁 + 前端检查/构建。
#
# Maven 把这些检查绑在 verify 阶段；Jeno 构建没有 Maven 生命周期，这里统一执行：
#   - 11 项仓库级 lint/架构/契约/文档守卫（与根 pom.xml exec-maven-plugin 一致）
#   - 前端样式/裸 fetch/API 类型/单测/类型检查/Vite 构建（npm run build）
#
# 用法：
#   bash scripts/lint.sh                    # 全量 lint + 前端构建
#   bash scripts/lint.sh --skip-frontend    # 只跑仓库级守卫（无 Node/npm 环境）
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"

SKIP_FRONTEND="${SKIP_FRONTEND_CHECKS:-0}"
for arg in "$@"; do
  case "$arg" in
    --skip-frontend) SKIP_FRONTEND=1 ;;
    -h|--help) sed -n '2,12p' "$0" | sed 's/^# \{0,1\}//'; exit 0 ;;
    *) echo "未知参数: $arg" >&2; exit 2 ;;
  esac
done

run_check() {
  echo "▶ $*"
  "$@"
}

run_check bash scripts/check-retired.sh
run_check bash scripts/check-guard-cwd.sh
run_check bash scripts/check-packages.sh
run_check bash scripts/check-unused-deps.sh
run_check bash scripts/check-cycles.sh
run_check bash scripts/check-deps.sh
run_check python3 scripts/check-format.py
run_check python3 scripts/check-contracts.py
run_check python3 scripts/check-docs.py
run_check bash scripts/check-project-boundaries.sh
run_check python3 scripts/check-pom-versions.py

if [ "$SKIP_FRONTEND" = "1" ]; then
  echo "⚠ 已跳过前端检查与构建（SKIP_FRONTEND_CHECKS=1 / --skip-frontend）"
else
  command -v npm >/dev/null 2>&1 || { echo "缺少 npm（无 Node 环境可显式 --skip-frontend）" >&2; exit 1; }
  (
    cd jujin-webui
    if [ ! -d node_modules ]; then
      echo "▶ npm ci --silent"
      npm ci --silent
    fi
    echo "▶ 前端检查、测试与构建（npm run build）"
    npm run build
  )
fi

echo "✅ lint 通过"
