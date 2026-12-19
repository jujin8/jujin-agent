#!/usr/bin/env bash
# cloud Agent 冒烟：起真实 CloudApp，检查健康与 JWT 保护的调度集群视角。
# 需要本机 PostgreSQL（默认 jujin8/dzb/root），不需要真实 LLM key。
#
# 用法：bash scripts/smoke-cloud.sh
# 前置：bash scripts/build-jeno.sh（或等价构建，确保 cloud-http 目标类已生成）
# 环境变量：SMOKE_RUNNER=jeno|maven（默认 auto：有 jeno 用 jeno，否则 maven）
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
PORT="${SMOKE_PORT:-18082}"
BASE="http://127.0.0.1:$PORT"
WORK="$(mktemp -d "${TMPDIR:-/tmp}/jujin-cloud-smoke.XXXXXX")"
LOG="$WORK/cloud.log"
PID=""

cleanup() {
    if [ -n "$PID" ]; then
        pkill -P "$PID" 2>/dev/null || true
        kill "$PID" 2>/dev/null || true
        wait "$PID" 2>/dev/null || true
    fi
    rm -rf "$WORK"
}
trap cleanup EXIT

JWT_SECRET="${JJ_CLOUD_JWT_SECRET:-$(openssl rand -hex 32)}"
ISSUER="${JJ_CLOUD_JWT_ISSUER:-jujin-bff}"
AUDIENCE="${JJ_CLOUD_JWT_AUDIENCE:-jujin-agent}"
PG_URL="${JJ_CLOUD_POSTGRES_URL:-jdbc:postgresql://127.0.0.1:5432/jujin8}"
PG_USER="${JJ_CLOUD_POSTGRES_USERNAME:-dzb}"
PG_PASSWORD="${JJ_CLOUD_POSTGRES_PASSWORD:-root}"

mkdir -p "$WORK/home" "$WORK/data"
export JJ_HOME="$WORK/home" JJ_DATA="$WORK/data" JJ_ALLOW_DEV_DATA=1
export FREEWAY_DATA_WARMUP_SKIP=true
export JJ_CLOUD_JWT_SECRET="$JWT_SECRET" JJ_CLOUD_JWT_ISSUER="$ISSUER" JJ_CLOUD_JWT_AUDIENCE="$AUDIENCE"
export JJ_CLOUD_POSTGRES_URL="$PG_URL" JJ_CLOUD_POSTGRES_USERNAME="$PG_USER" JJ_CLOUD_POSTGRES_PASSWORD="$PG_PASSWORD"
if [ -z "${JAVA_HOME:-}" ] && [ -d /opt/homebrew/opt/openjdk@25/libexec/openjdk.jdk/Contents/Home ]; then
    export JAVA_HOME=/opt/homebrew/opt/openjdk@25/libexec/openjdk.jdk/Contents/Home
fi

JENO_BIN="${JENO:-$HOME/.jeno/bin/jeno}"
if [ ! -x "$JENO_BIN" ] && command -v jeno >/dev/null 2>&1; then
    JENO_BIN="$(command -v jeno)"
fi
RUNNER="${SMOKE_RUNNER:-auto}"
if [ "$RUNNER" = "auto" ]; then
    if [ -x "$JENO_BIN" ]; then RUNNER=jeno; else RUNNER=maven; fi
fi
echo "▶ cloud agent smoke :$PORT (runner=$RUNNER)"
if [ "$RUNNER" = "jeno" ]; then
    [ -x "$JENO_BIN" ] || { echo "✗ 找不到 jeno（JENO=$JENO_BIN）" >&2; exit 1; }
    # 直接用 jeno 解析出的 classpath 启动 java，而不是 `jeno run`：后者会再 fork 一个
    # 子 JVM，终止 wrapper 会留下孤儿进程继续占用端口。
    CP="$(cd "$ROOT/jujin-cloud/cloud-http" && "$JENO_BIN" classpath --test \
        | tr ':' '\n' | grep -v '/target/test-classes$' \
        | awk 'BEGIN{first=1} {if(!first) printf ":"; printf "%s", $0; first=0}')"
    (cd "$ROOT/jujin-cloud/cloud-http" && java -cp "$CP" com.jujin.agent.cloud.http.CloudApp \
        "--freeway.http.server.port=$PORT") > "$LOG" 2>&1 &
    PID=$!
elif [ "$RUNNER" = "maven" ]; then
    MVN_ARGS=(-q)
    if [ "${MVN_OFFLINE:-1}" = "1" ]; then MVN_ARGS+=(-o); fi
    (cd "$ROOT" && mvn "${MVN_ARGS[@]}" -pl jujin-cloud/cloud-http exec:java \
        -Dexec.mainClass=com.jujin.agent.cloud.http.CloudApp \
        -Dfreeway.http.server.port="$PORT") > "$LOG" 2>&1 &
    PID=$!
else
    echo "✗ 未知 SMOKE_RUNNER=$RUNNER（支持 jeno|maven|auto）" >&2
    exit 2
fi

for i in $(seq 1 90); do
    if curl -sf "$BASE/healthz" >/dev/null 2>&1; then break; fi
    if ! kill -0 "$PID" 2>/dev/null; then
        echo "✗ CloudApp 提前退出" >&2
        tail -60 "$LOG" >&2 || true
        exit 1
    fi
    sleep 1
done

if ! curl -sf "$BASE/healthz" | grep -q '"status":"ok"'; then
    echo "✗ /healthz 未就绪" >&2
    tail -60 "$LOG" >&2 || true
    exit 1
fi

TOKEN="$(JWT_SECRET="$JWT_SECRET" ISSUER="$ISSUER" AUDIENCE="$AUDIENCE" python3 - <<'PY'
import os, json, base64, hmac, hashlib, time, uuid
def b(x): return base64.urlsafe_b64encode(x).decode().rstrip('=')
now = int(time.time())
header = {'alg': 'HS256', 'typ': 'JWT'}
payload = {'iss': os.environ['ISSUER'], 'aud': os.environ['AUDIENCE'],
           'sub': 'smoke-user', 'account_id': 'acc_smoke',
           'request_id': str(uuid.uuid4()), 'scope': 'chat diagnose report',
           'typ': 'agent', 'iat': now, 'exp': now + 300}
signing = b(json.dumps(header, separators=(',', ':')).encode()) + '.' + \
          b(json.dumps(payload, separators=(',', ':')).encode())
sig = b(hmac.new(os.environ['JWT_SECRET'].encode(), signing.encode(), hashlib.sha256).digest())
print(signing + '.' + sig)
PY
)"

# Cloud 对外只有 /internal/v1/*（BFF 入口）；/api/** 是 local 的路由前缀。
curl -sf -H "Authorization: Bearer $TOKEN" "$BASE/internal/v1/scheduler" | python3 -c '
import json, sys
s = json.load(sys.stdin)
assert s.get("leader") is True, s
assert s.get("mode") == "auto", s
assert s.get("tasks"), s
assert "recentRuns" in s, s
' || { echo "✗ /internal/v1/scheduler 云视角异常" >&2; tail -60 "$LOG" >&2; exit 1; }

# Prometheus /metrics 在 cloud 走 CloudAuthFilter，必须带内部 JWT。
[ "$(curl -s -o /dev/null -w '%{http_code}' "$BASE/metrics")" = "401" ] \
    || { echo "✗ /metrics 未受内部 JWT 保护" >&2; tail -60 "$LOG" >&2; exit 1; }
curl -sf -H "Authorization: Bearer $TOKEN" "$BASE/metrics" | grep -q 'freeway_http_requests_total' \
    || { echo "✗ /metrics 缺少 Freeway HTTP 指标" >&2; tail -60 "$LOG" >&2; exit 1; }

echo "✓ cloud agent smoke 通过（health/scheduler leader/recentRuns/metrics）"
