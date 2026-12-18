#!/usr/bin/env bash
# Cloud Agent 完整诊断 E2E。
#
# full 档的真实基线是 9–11 分钟（3 轮多空 + 2 轮风险，27 次 LLM 调用），
# 不是 300 秒。这个脚本用显式长超时等待最终 result，而不是把慢当失败。
#
# 前置：cloud Agent 已在 CLOUD_AGENT_URL 启动；当前 shell 已加载
#       ~/.jujin-agent/cloud-agent.env（JJ_CLOUD_* / LLM_*）。
set -euo pipefail

CLOUD_AGENT_URL="${CLOUD_AGENT_URL:-http://127.0.0.1:8082}"
CLOUD_DIAGNOSIS_CODE="${CLOUD_DIAGNOSIS_CODE:-600519}"
CLOUD_DIAGNOSIS_MODE="${CLOUD_DIAGNOSIS_MODE:-full}"
CLOUD_DIAGNOSIS_TIMEOUT_SECONDS="${CLOUD_DIAGNOSIS_TIMEOUT_SECONDS:-1200}"
CLOUD_ACCOUNT_ID="${CLOUD_ACCOUNT_ID:-acc_cloud_e2e}"
CLOUD_USER_ID="${CLOUD_USER_ID:-e2e-user}"
AUTO_OUT=0
if [ -n "${CLOUD_DIAGNOSIS_OUTPUT:-}" ]; then
  OUT="$CLOUD_DIAGNOSIS_OUTPUT"
else
  OUT="$(mktemp "${TMPDIR:-/tmp}/cloud-diagnosis-e2e.XXXXXX.sse")"
  AUTO_OUT=1
  trap 'if [ "${AUTO_OUT:-0}" = "1" ]; then rm -f "$OUT" || true; fi' EXIT
fi

need() {
  local name="$1"
  if [ -z "${!name:-}" ]; then
    echo "✗ 缺少环境变量 ${name}；先执行：" >&2
    echo "  set -a; . ~/.jujin-agent/cloud-agent.env; set +a" >&2
    exit 2
  fi
}
need JJ_CLOUD_JWT_SECRET
need JJ_CLOUD_JWT_ISSUER
need JJ_CLOUD_JWT_AUDIENCE

# workflow_dispatch 输入来自人工，仍按白名单校验，避免拼进 URL/curl 参数时产生注入面。
if [[ ! "$CLOUD_DIAGNOSIS_CODE" =~ ^[A-Za-z0-9._-]{1,16}$ ]]; then
  echo "✗ CLOUD_DIAGNOSIS_CODE 非法：$CLOUD_DIAGNOSIS_CODE" >&2
  exit 2
fi
if [ "$CLOUD_DIAGNOSIS_MODE" != "light" ] && [ "$CLOUD_DIAGNOSIS_MODE" != "full" ]; then
  echo "✗ CLOUD_DIAGNOSIS_MODE 只支持 light|full：$CLOUD_DIAGNOSIS_MODE" >&2
  exit 2
fi
if [[ ! "$CLOUD_DIAGNOSIS_TIMEOUT_SECONDS" =~ ^[0-9]+$ ]] \
    || [ "$CLOUD_DIAGNOSIS_TIMEOUT_SECONDS" -lt 1 ] \
    || [ "$CLOUD_DIAGNOSIS_TIMEOUT_SECONDS" -gt 3600 ]; then
  echo "✗ CLOUD_DIAGNOSIS_TIMEOUT_SECONDS 必须是 1..3600 的整数：$CLOUD_DIAGNOSIS_TIMEOUT_SECONDS" >&2
  exit 2
fi

if ! curl -sf -m 3 "$CLOUD_AGENT_URL/healthz" >/dev/null; then
  echo "✗ Cloud Agent 不可达：${CLOUD_AGENT_URL}（先启动 CloudApp）" >&2
  exit 2
fi

TOKEN="$(python3 - <<'PY'
import os, json, base64, hmac, hashlib, time, uuid
def b(x): return base64.urlsafe_b64encode(x).decode().rstrip('=')
now = int(time.time())
header = {'alg':'HS256','typ':'JWT'}
payload = {
    'iss': os.environ['JJ_CLOUD_JWT_ISSUER'],
    'aud': os.environ['JJ_CLOUD_JWT_AUDIENCE'],
    'sub': os.environ.get('CLOUD_USER_ID', 'e2e-user'),
    'account_id': os.environ.get('CLOUD_ACCOUNT_ID', 'acc_cloud_e2e'),
    'request_id': str(uuid.uuid4()),
    'scope': 'chat diagnose report',
    'typ': 'agent',
    'iat': now,
    'exp': now + 3600,
}
signing = b(json.dumps(header, separators=(',', ':')).encode()) + '.' + \
          b(json.dumps(payload, separators=(',', ':')).encode())
sig = b(hmac.new(os.environ['JJ_CLOUD_JWT_SECRET'].encode(), signing.encode(),
                 hashlib.sha256).digest())
print(signing + '.' + sig)
PY
)"

echo "▶ Cloud 完整诊断 $CLOUD_DIAGNOSIS_CODE mode=$CLOUD_DIAGNOSIS_MODE"
echo "  timeout=${CLOUD_DIAGNOSIS_TIMEOUT_SECONDS}s output=$OUT"
START=$(date +%s)
set +e
HTTP="$(curl -sS -N --max-time "$CLOUD_DIAGNOSIS_TIMEOUT_SECONDS" \
  -H "Authorization: Bearer $TOKEN" \
  -H 'Accept: text/event-stream' \
  -o "$OUT" -w '%{http_code}' \
  "$CLOUD_AGENT_URL/internal/v1/analysis/$CLOUD_DIAGNOSIS_CODE/stream?mode=$CLOUD_DIAGNOSIS_MODE")"
RC=$?
set -e
ELAPSED=$(( $(date +%s) - START ))

if [ "$RC" -ne 0 ]; then
  echo "✗ E2E 未完成（curl rc=${RC}，耗时 ${ELAPSED}s，timeout=${CLOUD_DIAGNOSIS_TIMEOUT_SECONDS}s）" >&2
  echo "  最后事件：" >&2
  tail -n 4 "$OUT" >&2 || true
  echo "  full 诊断基线约 9–11 分钟；把 CLOUD_DIAGNOSIS_TIMEOUT_SECONDS 调到 1200 再跑。" >&2
  exit 1
fi
if [ "$HTTP" != "200" ]; then
  echo "✗ E2E HTTP ${HTTP}（耗时 ${ELAPSED}s）" >&2
  head -c 500 "$OUT" >&2 || true
  echo >&2
  exit 1
fi
if ! grep -q '"status":"result"' "$OUT"; then
  echo "✗ 流结束但没有最终 result（耗时 ${ELAPSED}s）" >&2
  tail -n 8 "$OUT" >&2 || true
  exit 1
fi

echo "✓ E2E 完成：HTTP 200，耗时 ${ELAPSED}s，最终 result 已收到"
echo "  完整 SSE：$OUT"
grep '"status":"result"' "$OUT" | tail -n 1 | cut -c1-500
