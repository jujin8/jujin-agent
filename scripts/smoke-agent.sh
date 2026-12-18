#!/usr/bin/env bash
# local Agent 冒烟：起真实 jar，检查健康、会话、调度与指标端点。
# 不需要 LLM key / 真实行情：用临时 JJ_HOME/JJ_DATA，跳过数据预热。
#
# 用法：bash scripts/smoke-agent.sh
# 前置：mvn -pl jujin-local/local-app -am package -DskipTests -DskipFrontend=true
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
if [ -n "${SMOKE_PORT:-}" ]; then
    PORT="$SMOKE_PORT"
else
    PORT="$(python3 - <<'PY'
import socket
s = socket.socket()
s.bind(("127.0.0.1", 0))
print(s.getsockname()[1])
s.close()
PY
)"
fi
JAR="${SMOKE_JAR:-$ROOT/jujin-local/local-app/target/jujin-agent.jar}"
WORK="$(mktemp -d "${TMPDIR:-/tmp}/jujin-agent-smoke.XXXXXX")"
BASE="http://127.0.0.1:$PORT"
PID=""

cleanup() {
    if [ -n "$PID" ]; then
        kill "$PID" 2>/dev/null || true
        wait "$PID" 2>/dev/null || true
    fi
    rm -rf "$WORK"
}
trap cleanup EXIT

if [ ! -f "$JAR" ]; then
    echo "✗ 缺少 ${JAR}；先跑：mvn -pl jujin-local/local-app -am package -DskipTests -DskipFrontend=true" >&2
    exit 2
fi

mkdir -p "$WORK/home" "$WORK/data"
JJ_HOME="$WORK/home" JJ_DATA="$WORK/data" JJ_ALLOW_DEV_DATA=1 \
FREEWAY_DATA_WARMUP_SKIP=true \
    java -Dfreeway.http.server.port="$PORT" -jar "$JAR" > "$WORK/agent.log" 2>&1 &
PID=$!

echo "▶ local agent smoke :$PORT (pid=$PID)"
for i in $(seq 1 60); do
    if ! kill -0 "$PID" 2>/dev/null; then
        echo "✗ agent 提前退出" >&2
        tail -40 "$WORK/agent.log" >&2 || true
        exit 1
    fi
    if curl -sf "$BASE/healthz" >/dev/null 2>&1; then break; fi
    sleep 1
done
if ! kill -0 "$PID" 2>/dev/null; then
    echo "✗ agent 提前退出" >&2
    tail -40 "$WORK/agent.log" >&2 || true
    exit 1
fi

if ! curl -sf "$BASE/healthz" | grep -q '"status":"ok"'; then
    echo "✗ /healthz 未就绪" >&2
    tail -40 "$WORK/agent.log" >&2 || true
    exit 1
fi

curl -sf "$BASE/api/sessions" | grep -q 'sessions' \
    || { echo "✗ /api/sessions 返回异常" >&2; exit 1; }
curl -sf "$BASE/api/scheduler" | python3 -c '
import json, sys
s = json.load(sys.stdin)
assert s.get("leader") is True, s
assert s.get("mode") == "auto", s
assert s.get("tasks"), s
' || { echo "✗ /api/scheduler 集群视角异常" >&2; exit 1; }
curl -sf "$BASE/api/metrics/llm" | grep -q 'requests' \
    || { echo "✗ /api/metrics/llm 返回异常" >&2; exit 1; }
curl -sf "$BASE/api/chat/history" | grep -q 'sessions' \
    || { echo "✗ /api/chat/history 返回异常" >&2; exit 1; }
curl -sf "$BASE/metrics" | grep -q 'freeway_http_requests_total' \
    || { echo "✗ /metrics 缺少 Freeway HTTP 指标" >&2; tail -40 "$WORK/agent.log" >&2; exit 1; }

echo "✓ local agent smoke 通过（health/sessions/scheduler/metrics/prometheus/history）"
