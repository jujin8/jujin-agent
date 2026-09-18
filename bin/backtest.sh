#!/bin/bash
# jujin-agent 回测运行器 — 通过 CLI（HTTP）跑策略回测
# Usage: bin/backtest.sh [--strategy momentum|value|garp|aigu|all] [--from 2025-01-01] [--to 2026-08-18]
# 默认: 全部 4 策略, 2022-10-01 → 2026-08-18
set -e

APP_DIR="$(cd "$(dirname "$0")/.." && pwd)"
JAR="$(ls "$APP_DIR"/jujin-agent-cli/target/jujin-agent-cli-*.jar 2>/dev/null | grep -Ev -- '-(sources|javadoc)\.jar$' | head -1)"
[ -n "$JAR" ] || { echo "ERROR: CLI jar not found, run: mvn -pl jujin-agent-cli package -DskipTests"; exit 1; }

STRATEGY=all
FROM=2022-10-01
TO=$(date +%F)  # 今天（旧版硬编码已过期）

while [ $# -gt 0 ]; do
    case "$1" in
        --strategy) STRATEGY="$2"; shift 2 ;;
        --from)     FROM="$2"; shift 2 ;;
        --to)       TO="$2"; shift 2 ;;
        *) echo "Usage: $0 [--strategy momentum|value|garp|aigu|all] [--from DATE] [--to DATE]"; exit 1 ;;
    esac
done

run_one() {
    echo "===== $1  $FROM → $TO ====="
    java -jar "$JAR" backtest --strategy "$1" --from "$FROM" --to "$TO" 2>&1 | tail -1
}

case "$STRATEGY" in
    all)
        for s in momentum value garp aigu; do run_one "$s"; done
        ;;
    momentum|value|garp|aigu)
        run_one "$STRATEGY"
        ;;
    *)
        echo "Unknown strategy: $STRATEGY (momentum|value|garp|aigu|all)"
        exit 1
        ;;
esac

echo "===== 最近回测列表 ====="
java -jar "$JAR" backtest --list 2>&1 | head -12