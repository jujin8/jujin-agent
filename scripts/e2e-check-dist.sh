#!/bin/bash
# local_dist 完整闭环校验：
#   启动 → /api/setup 测连/保存 → 对话 → 工具调用 → 后台回填 → 停止
#
# 数据根用临时 JJ_DATA（显式覆盖优先），并断言不会出现 <安装目录>/bin/data。
#
# 默认使用临时 JJ_HOME + 最小种子数据根（20 只股票），不会碰真实账户/行情。
# 想用现有行情库验证回填：
#   bin/e2e-check.sh --data /path/to/data
#
# 依赖：bash、java、curl、python3（只用于本地 stub 网关/JSON 断言）。
set -euo pipefail

DIST_DIR="$(cd "$(dirname "$0")/.." && pwd)"
START="$DIST_DIR/bin/jujin-agent.sh"
KEEP=0
DATA_ARG=""
while [ $# -gt 0 ]; do
    case "$1" in
        --data)
            [ $# -ge 2 ] || { echo "缺少 --data 的值" >&2; exit 2; }
            DATA_ARG="$2"; shift 2 ;;
        --keep) KEEP=1; shift ;;
        -h|--help)
            echo "用法: $(basename "$0") [--data <已初始化的公开数据根>] [--keep]"
            echo "  --data 为空时使用临时种子数据根（20 只股票）。"
            exit 0 ;;
        *) echo "未知参数: $1" >&2; exit 2 ;;
    esac
done
[ -x "$START" ] || { echo "ERROR: 缺少 $START" >&2; exit 1; }
for bin in curl python3 java; do
    command -v "$bin" >/dev/null 2>&1 || { echo "ERROR: 需要 $bin" >&2; exit 1; }
done

TMP="$(mktemp -d "${TMPDIR:-/tmp}/jujin-e2e.XXXXXX")"
export JJ_HOME="$TMP/home"
mkdir -p "$JJ_HOME"
STUB_PID=""
APP_STARTED=0
PORT=""

cleanup() {
    if [ -n "$PORT" ]; then
        curl -sf -X DELETE "http://127.0.0.1:$PORT/api/data/backfill" >/dev/null 2>&1 || true
    fi
    if [ "$APP_STARTED" = "1" ]; then
        "$START" stop >/dev/null 2>&1 || true
    fi
    if [ -n "$STUB_PID" ]; then
        kill "$STUB_PID" >/dev/null 2>&1 || true
        wait "$STUB_PID" 2>/dev/null || true
    fi
    if [ "$KEEP" = "1" ]; then
        echo "保留临时目录: $TMP"
    else
        rm -rf "$TMP"
    fi
}
trap cleanup EXIT
fail() { echo "ERROR: $*" >&2; exit 1; }

# ── 数据根 ────────────────────────────────────────────────
if [ -n "$DATA_ARG" ]; then
    DATA_DIR="$(cd "$DATA_ARG" && pwd)"
    [ -f "$DATA_DIR/market/stocks.jsonl" ] || fail "$DATA_DIR 不是已初始化的行情数据根（缺 market/stocks.jsonl）"
    echo "✓ 数据根: ${DATA_DIR}（现有行情库）"
else
    DATA_DIR="$TMP/data"
    mkdir -p "$DATA_DIR/market"
    printf 'layout=1\ncreated_at=2026-01-01T00:00:00Z\n' > "$DATA_DIR/.jujin-data-root"
    # 20 只种子股票 + 慢速回填，保证测试能在 running 状态观察到后台任务。
    cat > "$JJ_HOME/config.json" <<'JSON'
{"data":{"backfill":{"parallelism":1,"throttle-ms":1000}}}
JSON
    cat > "$DATA_DIR/market/stocks.jsonl" <<'JSON'
{"_meta":{"v":1,"kind":"stocks"}}
{"code":"600519","name":"贵州茅台","market":"CN","exchange":"SSE","board":"MAIN","area":"贵州"}
{"code":"000001","name":"平安银行","market":"CN","exchange":"SZSE","board":"MAIN","area":"深圳"}
{"code":"000002","name":"万科A","market":"CN","exchange":"SZSE","board":"MAIN","area":"深圳"}
{"code":"300750","name":"宁德时代","market":"CN","exchange":"SZSE","board":"GEM","area":"福建"}
{"code":"601318","name":"中国平安","market":"CN","exchange":"SSE","board":"MAIN","area":"深圳"}
{"code":"600036","name":"招商银行","market":"CN","exchange":"SSE","board":"MAIN","area":"深圳"}
{"code":"000858","name":"五粮液","market":"CN","exchange":"SZSE","board":"MAIN","area":"四川"}
{"code":"002594","name":"比亚迪","market":"CN","exchange":"SZSE","board":"MAIN","area":"深圳"}
{"code":"601988","name":"中国银行","market":"CN","exchange":"SSE","board":"MAIN","area":"北京"}
{"code":"600030","name":"中信证券","market":"CN","exchange":"SSE","board":"MAIN","area":"深圳"}
{"code":"601398","name":"工商银行","market":"CN","exchange":"SSE","board":"MAIN","area":"北京"}
{"code":"600900","name":"长江电力","market":"CN","exchange":"SSE","board":"MAIN","area":"北京"}
{"code":"000333","name":"美的集团","market":"CN","exchange":"SZSE","board":"MAIN","area":"广东"}
{"code":"600276","name":"恒瑞医药","market":"CN","exchange":"SSE","board":"MAIN","area":"江苏"}
{"code":"601012","name":"隆基绿能","market":"CN","exchange":"SSE","board":"MAIN","area":"陕西"}
{"code":"300059","name":"东方财富","market":"CN","exchange":"SZSE","board":"GEM","area":"上海"}
{"code":"600887","name":"伊利股份","market":"CN","exchange":"SSE","board":"MAIN","area":"内蒙古"}
{"code":"000651","name":"格力电器","market":"CN","exchange":"SZSE","board":"MAIN","area":"广东"}
{"code":"601166","name":"兴业银行","market":"CN","exchange":"SSE","board":"MAIN","area":"福建"}
{"code":"600309","name":"万华化学","market":"CN","exchange":"SSE","board":"MAIN","area":"山东"}
JSON
    echo "✓ 数据根: ${DATA_DIR}（临时种子，20 只股票）"
fi
export JJ_DATA="$DATA_DIR"
[ ! -e "$DIST_DIR/bin/data" ] || fail "$DIST_DIR/bin/data 存在：发行包数据根仍然落在 bin/（启动器未设置 JJ_DATA）"

# ── 本地 OpenAI 兼容 stub ────────────────────────────────
LLM_PORT="$(python3 - <<'PY'
import socket
s = socket.socket()
s.bind(("127.0.0.1", 0))
print(s.getsockname()[1])
s.close()
PY
)"
STUB="$TMP/llm_stub.py"
cat > "$STUB" <<'PY'
import json
import sys
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

PORT = int(sys.argv[1])
CALLS = 0

def completion(content=None, tool_calls=None, finish="stop"):
    msg = {"role": "assistant", "content": content}
    if tool_calls:
        msg["tool_calls"] = tool_calls
    return {
        "id": "stub", "object": "chat.completion", "created": 0, "model": "stub-model",
        "choices": [{"index": 0, "finish_reason": finish, "message": msg}],
        "usage": {"prompt_tokens": 1, "completion_tokens": 1, "total_tokens": 2},
    }

class H(BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass

    def sendj(self, code, obj):
        raw = json.dumps(obj, ensure_ascii=False).encode()
        self.send_response(code)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(raw)))
        self.end_headers()
        self.wfile.write(raw)

    def do_GET(self):
        if self.path.split("?")[0].endswith("/models"):
            self.sendj(200, {"object": "list", "data": [{"id": "stub-model"}]})
        else:
            self.sendj(404, {"error": "not found"})

    def do_POST(self):
        global CALLS
        if not self.path.split("?")[0].endswith("/chat/completions"):
            self.sendj(404, {"error": "not found"})
            return
        n = int(self.headers.get("Content-Length", "0") or 0)
        body = json.loads(self.rfile.read(n) or b"{}")
        CALLS += 1
        messages = body.get("messages") or []
        tools = body.get("tools") or []
        print(f"CALL {CALLS} messages={len(messages)} tools={len(tools)}", flush=True)
        tool_msgs = [m for m in messages if m.get("role") == "tool"]
        if tool_msgs:
            text = " ".join(str(tool_msgs[-1].get("content") or "").split())
            self.sendj(200, completion("工具调用已执行，返回：" + text[:300]))
            return
        names = [t.get("function", {}).get("name") for t in tools]
        if "data_coverage" in names:
            name, args = "data_coverage", "{}"
        elif "search_stock" in names:
            name, args = "search_stock", json.dumps({"query": "茅台"}, ensure_ascii=False)
        elif names:
            name, args = names[0], "{}"
        else:
            self.sendj(200, completion("ok"))
            return
        print(f"TOOL {name} args={args}", flush=True)
        self.sendj(200, completion(tool_calls=[{
            "id": "call_e2e", "type": "function",
            "function": {"name": name, "arguments": args},
        }], finish="tool_calls"))

ThreadingHTTPServer(("127.0.0.1", PORT), H).serve_forever()
PY
python3 -u "$STUB" "$LLM_PORT" > "$TMP/llm.log" 2>&1 &
STUB_PID=$!
for _ in $(seq 1 50); do
    curl -sf "http://127.0.0.1:$LLM_PORT/v1/models" >/dev/null 2>&1 && break
    sleep 0.2
done
curl -sf "http://127.0.0.1:$LLM_PORT/v1/models" >/dev/null \
    || fail "stub 网关未启动（日志 $TMP/llm.log）"
echo "✓ stub 网关: http://127.0.0.1:$LLM_PORT/v1"

# ── 启动 ─────────────────────────────────────────────────
"$START" start 0 >"$TMP/app-start.log" 2>&1 || { cat "$TMP/app-start.log" >&2; fail "启动失败"; }
APP_STARTED=1
PORT="$(cat "$JJ_HOME/runtime/agent.port" 2>/dev/null || true)"
[ -n "$PORT" ] || fail "没有生成 runtime/agent.port"
BASE="http://127.0.0.1:$PORT"
echo "✓ 启动: $BASE"
[ "$(curl -s -o /dev/null -w '%{http_code}' "$BASE/healthz")" = "200" ] || fail "/healthz 不是 200"
[ "$(curl -s -o /dev/null -w '%{http_code}' "$BASE/setup")" = "200" ] || fail "/setup 不是 200"
curl -sf "$BASE/setup" | grep -q 'id="app"' || fail "/setup 不是 SPA 页面"
echo "✓ /healthz 200 /setup 200（SPA）"
[ ! -e "$DIST_DIR/bin/data" ] || fail "$DIST_DIR/bin/data 存在：显式 JJ_DATA 未生效，数据落进了 bin/"
for _ in $(seq 1 20); do
    [ -f "$DATA_DIR/quote.db" ] && break
    sleep 0.5
done
[ -f "$DATA_DIR/quote.db" ] || fail "公开库未写入 JJ_DATA=$DATA_DIR"
echo "✓ 数据根: ${DATA_DIR}（${DIST_DIR}/bin/data 不存在）"

# ── setup：测试 + 保存 ───────────────────────────────────
TEST_BODY="{\"baseUrl\":\"http://127.0.0.1:$LLM_PORT/v1\",\"fastModel\":\"stub-model\",\"deepModel\":\"stub-model\",\"apiKey\":\"e2e-key\"}"
TEST_RESULT="$(curl -sf -X POST "$BASE/api/setup/llm/test" -H 'Content-Type: application/json' -d "$TEST_BODY")" \
    || fail "setup/llm/test 请求失败"
echo "$TEST_RESULT" | python3 -c 'import json,sys; d=json.load(sys.stdin); assert d["ok"] is True, d; assert all(c["ok"] for c in d["checks"]), d'
echo "✓ /api/setup/llm/test 双模型通过"

SAVE_BODY="{\"scope\":\"account\",\"values\":{\"LLM_BASE_URL\":\"http://127.0.0.1:$LLM_PORT/v1\",\"LLM_FAST_MODEL\":\"stub-model\",\"LLM_DEEP_MODEL\":\"stub-model\",\"LLM_API_KEY\":\"e2e-key\"},\"clear\":[\"LLM_BACKUP_URL\"]}"
curl -sf -X PUT "$BASE/api/settings/keys" -H 'Content-Type: application/json' -d "$SAVE_BODY" >/dev/null \
    || fail "保存 setup 配置失败"
STATUS="$(curl -sf "$BASE/api/setup/status?probe=1")" || fail "读取 setup/status 失败"
echo "$STATUS" | python3 -c 'import json,sys; d=json.load(sys.stdin); assert d["llm"]["configured"] is True, d; assert d["llm"]["keySource"]=="account", d; assert d["llm"]["verified"]=={"fast":True,"deep":True}, d; assert d["nextStep"]=="READY", d; assert d["llm"]["backupConfigured"] is False, d'
echo "✓ setup 已配置、已验证、备用网关已清空"

# ── 对话 + 工具调用 ─────────────────────────────────────
CHAT_BODY='{"message":"查一下当前的数据覆盖情况","sessionId":"main","hitl":true}'
CHAT="$(curl -sf --max-time 60 -X POST "$BASE/api/chat" -H 'Content-Type: application/json' -d "$CHAT_BODY")" \
    || fail "chat 请求失败"
echo "$CHAT" | python3 -c 'import json,sys; d=json.load(sys.stdin); assert d.get("type")=="TEXT", d; assert "工具调用已执行" in (d.get("text") or ""), d; assert "数据覆盖度" in (d.get("text") or ""), d'
grep -q 'TOOL data_coverage' "$TMP/llm.log" || fail "stub 日志没有 data_coverage 工具调用"
echo "✓ 对话完成，data_coverage 工具已执行"
echo "$CHAT" | python3 -c 'import json,sys; print("  回复:", (json.load(sys.stdin).get("text") or "")[:180].replace("\n"," "))'

# ── 后台回填 ─────────────────────────────────────────────
backfill_running() {
    curl -sf "$BASE/api/data/backfill/progress" | python3 -c 'import json,sys; d=json.load(sys.stdin); print("1" if d.get("running") or d.get("status")=="running" else "0")'
}
RUNNING=0
for _ in $(seq 1 60); do
    if [ "$(backfill_running)" = "1" ]; then RUNNING=1; break; fi
    sleep 0.5
done
if [ "$RUNNING" = "0" ]; then
    # 自动启动可能被前置失败挡住/窗口太短：显式启动一次，仍然验证异步后台链路。
    curl -sf -X POST "$BASE/api/data/backfill?phases=kline_daily,periods,adjfactor" >/dev/null \
        || fail "后台回填无法启动"
    for _ in $(seq 1 10); do
        if [ "$(backfill_running)" = "1" ]; then RUNNING=1; break; fi
        sleep 0.2
    done
fi
[ "$RUNNING" = "1" ] || fail "后台回填没有进入 running"
PROGRESS="$(curl -sf "$BASE/api/data/backfill/progress")"
echo "$PROGRESS" | python3 -c 'import json,sys; d=json.load(sys.stdin); w=(d.get("windows") or [{}])[0]; print("✓ 后台回填 running: percent=%s floor=%s window=%s→%s" % (d.get("percent"), d.get("floorDate"), w.get("start"), w.get("end")))'

# 收尾：暂停回填（避免测试继续打数据源）。
# 暂停要等在途请求返回后才生效，固定 sleep 1s 会偶发失败，这里轮询到 running=false。
curl -sf -X DELETE "$BASE/api/data/backfill" >/dev/null || true
PAUSED=0
for _ in $(seq 1 30); do
    sleep 0.5
    if curl -sf "$BASE/api/data/backfill/progress" \
        | python3 -c 'import json,sys; sys.exit(0 if json.load(sys.stdin).get("running") is False else 1)' 2>/dev/null; then
        PAUSED=1
        break
    fi
done
[ "$PAUSED" = "1" ] || fail "回填没有在 15s 内暂停（查看 $TMP/app-start.log 与 $BASE/api/data/backfill/progress）"
echo "✓ 回填已暂停"

"$START" stop >/dev/null
APP_STARTED=0
echo "✅ local_dist 闭环 E2E 通过"
echo "   dist: $DIST_DIR"
echo "   data: $DATA_DIR"
