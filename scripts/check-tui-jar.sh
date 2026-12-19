#!/bin/bash
# TUI 入口回归：启动器必须使用 jujin-local/local-cli 的 shaded jar，而不是 app jar。
# app 刻意不依赖 cli；把 app jar 当 TUI classpath 会在运行时 NoClassDefFoundError。
set -e

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
JAR="$(ls -t "$ROOT"/jujin-local/local-cli/target/jujin-local-cli-*.jar 2>/dev/null \
    | grep -v -e sources -e javadoc -e original | head -1 || true)"

if [ -z "$JAR" ] || [ ! -f "$JAR" ]; then
    echo "ERROR: 未找到 jujin-local-cli shaded jar；先执行 Jeno/Maven 打包" >&2
    exit 1
fi

if ! jar tf "$JAR" | grep -q '^com/jujin/agent/cli/TuiMain.class$'; then
    echo "ERROR: $JAR 不含 TuiMain —— TUI 启动器会找不到主类" >&2
    exit 1
fi

# 启动器不得再指向重构前的旧模块目录（否则源码态 TUI/build 会直接失败）。
if grep -R -nE 'jujin-local-app|jujin-local-cli/target' "$ROOT/bin" >/dev/null 2>&1; then
    echo "ERROR: bin/ 仍引用重构前旧模块路径：" >&2
    grep -R -nE 'jujin-local-app|jujin-local-cli/target' "$ROOT/bin" >&2
    exit 1
fi

# 启动器参数解析不能把 --base 当未知参数（曾与文档不一致）。
bash "$ROOT/bin/tui.sh" --help >/dev/null
echo "TUI jar/launcher smoke ok: $JAR"
