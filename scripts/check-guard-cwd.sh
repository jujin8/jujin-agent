#!/usr/bin/env bash
# 守卫脚本的 cwd / false-green 回归自测。
#
# 背景：守卫曾经依赖"从 repo 根目录调用"，并在模块拆分后 grep 到 0 个文件却仍然
# 输出绿色（false-green）。本脚本钉住两件事：
#   1. 从任意 cwd（这里用临时目录）用绝对路径调用守卫，必须仍然成功；
#   2. 把守卫复制到没有真实模块的假 root，必须明确失败 —— 扫不到目标不等于通过。
#
# 用法：bash scripts/check-guard-cwd.sh    （绑在 mvn verify；失败即非零退出）

set -u
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
fail=0
WORK="$(mktemp -d "${TMPDIR:-/tmp}/jujin-guard-cwd.XXXXXX")"
trap 'rm -rf "$WORK"' EXIT

cd "$WORK" || { echo "❌ 无法进入临时目录 $WORK"; exit 1; }
echo "==> cwd=$WORK（repo root=$ROOT）"

run_ok() { # $1=标签，其余=命令
    local label="$1"; shift
    local log="$WORK/ok-$label.log"
    if "$@" >"$log" 2>&1; then
        echo "✅ $label：从非 repo cwd 用绝对路径运行通过"
    else
        echo "❌ $label：从非 repo cwd 运行失败（这会让 CI/本地结果不一致）"
        tail -20 "$log" | sed 's/^/   /'
        fail=1
    fi
}

run_must_fail() { # $1=标签，其余=命令
    local label="$1"; shift
    local log="$WORK/fail-$label.log"
    if "$@" >"$log" 2>&1; then
        echo "❌ $label：假 root 下竟然通过（false-green：扫描目标为空却报绿）"
        tail -20 "$log" | sed 's/^/   /'
        fail=1
    else
        echo "✅ $label：假 root 下按预期失败"
    fi
}

# ── 1. 真实 repo：从临时 cwd 用绝对路径调用 ─────────────────────
run_ok check-retired       bash "$ROOT/scripts/check-retired.sh"
run_ok check-packages      bash "$ROOT/scripts/check-packages.sh"
run_ok check-unused-deps   bash "$ROOT/scripts/check-unused-deps.sh"
run_ok check-pom-versions  python3 "$ROOT/scripts/check-pom-versions.py"
run_ok check-format        python3 "$ROOT/scripts/check-format.py"

# ── 2. 假 root：只有脚本，没有任何模块/源码/POM ──────────────────
FAKE="$WORK/fake-root"
mkdir -p "$FAKE/scripts"
cp "$ROOT/scripts/check-retired.sh" "$FAKE/scripts/check-retired.sh"
cp "$ROOT/scripts/check-packages.sh" "$FAKE/scripts/check-packages.sh"
cp "$ROOT/scripts/check-unused-deps.sh" "$FAKE/scripts/check-unused-deps.sh"
cp "$ROOT/scripts/check-pom-versions.py" "$FAKE/scripts/check-pom-versions.py"

run_must_fail check-retired      bash "$FAKE/scripts/check-retired.sh"
run_must_fail check-packages     bash "$FAKE/scripts/check-packages.sh"
run_must_fail check-unused-deps  bash "$FAKE/scripts/check-unused-deps.sh"
run_must_fail check-pom-versions python3 "$FAKE/scripts/check-pom-versions.py"

if [ "$fail" -eq 0 ]; then
    echo "✅ 守卫 cwd/空目标自测通过（真实 repo 5 项 + 假 root 4 项）"
fi
exit "$fail"
