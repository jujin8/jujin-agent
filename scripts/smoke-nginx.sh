#!/usr/bin/env bash
# Nginx 生产配置冒烟：临时证书 + stub BFF，验证 301/health/meta/内部接口/新路径/SSE 分帧。
# 用法：bash scripts/smoke-nginx.sh
# 依赖：nginx、openssl、curl、python3。
#
# 说明：stub BFF 只证明 Nginx 的路径与 SSE 不缓冲；真实 BFF/Cloud 的 SSE 业务验收
# 需要真实凭据与域名，本脚本不覆盖。
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
WORK="$(mktemp -d "${TMPDIR:-/tmp}/jujin-nginx-smoke.XXXXXX")"
HTTP_PORT="${SMOKE_HTTP_PORT:-18080}"
HTTPS_PORT="${SMOKE_HTTPS_PORT:-18443}"
BFF_PORT="${SMOKE_BFF_PORT:-18081}"
NGINX="${NGINX_BIN:-nginx}"
BFF_PID=""
NGINX_STARTED=0

cleanup() {
    if [ "$NGINX_STARTED" = "1" ]; then
        "$NGINX" -p "$WORK/nginx" -c "$WORK/nginx/nginx.conf" -s quit 2>/dev/null || true
    fi
    if [ -n "$BFF_PID" ]; then kill "$BFF_PID" 2>/dev/null || true; fi
    rm -rf "$WORK"
}
trap cleanup EXIT

mkdir -p "$WORK/nginx/logs" "$WORK/nginx/tls" "$WORK/nginx/frontend"
printf '<html>smoke</html>' > "$WORK/nginx/frontend/index.html"
openssl req -x509 -newkey rsa:2048 -nodes -days 1 -subj '/CN=localhost' \
  -keyout "$WORK/nginx/tls/localhost.key" -out "$WORK/nginx/tls/localhost.pem" >/dev/null 2>&1

# Stub BFF：只负责证明 Nginx 的路径与 SSE 头；不模拟业务。
# SSE 故意分两次 flush（间隔 0.5s），Nginx 一旦缓冲就会一次性到达。
cat > "$WORK/bff.py" <<'PY'
import http.server, json, sys, time
port = int(sys.argv[1])

class H(http.server.BaseHTTPRequestHandler):
    protocol_version = 'HTTP/1.1'

    def log_message(self, *a):
        pass

    def _json(self, obj):
        b = json.dumps(obj).encode()
        self.send_response(200)
        self.send_header('Content-Type', 'application/json')
        self.send_header('Content-Length', str(len(b)))
        self.end_headers()
        self.wfile.write(b)

    def _not_found(self):
        self.send_response(404)
        self.send_header('Content-Length', '0')
        self.end_headers()

    def do_GET(self):
        if self.path == '/healthz':
            self._json({'status': 'ok'})
        elif self.path == '/readyz':
            self._json({'status': 'ready', 'service': 'jujin-bff'})
        elif self.path == '/meta':
            self._json({'apiBase': '/bff/v1'})
        elif self.path == '/bff/v1/ping':
            self._json({'pong': True})
        elif self.path == '/bff/v1/sessions/smoke/events':
            # 会话事件 SSE：与聊天流同策略，必须逐帧到达。
            self.send_response(200)
            self.send_header('Content-Type', 'text/event-stream')
            self.send_header('Cache-Control', 'no-cache')
            self.send_header('Connection', 'close')
            self.end_headers()
            self.wfile.write(b'event: message\ndata: {"type":"message"}\n\n')
            self.wfile.flush()
            time.sleep(0.3)
            self.wfile.write(b'event: turn_state\ndata: {"state":"IDLE"}\n\n')
            self.wfile.flush()
            self.close_connection = True
        else:
            self._not_found()

    def do_POST(self):
        if self.path == '/bff/v1/payments/callback':
            # 支付回调走普通 API 前缀；只证明路径被代理、状态码透传。
            self.send_response(204)
            self.send_header('Content-Length', '0')
            self.end_headers()
            return
        if self.path != '/bff/v1/chat/stream':
            self._not_found()
            return
        self.send_response(200)
        self.send_header('Content-Type', 'text/event-stream')
        self.send_header('Cache-Control', 'no-cache')
        self.send_header('Connection', 'close')
        self.end_headers()
        # 第一帧
        self.wfile.write(b'event: delta\ndata: {"text":"hel"}\n\n')
        self.wfile.flush()
        time.sleep(0.5)
        # 第二帧
        self.wfile.write(b'event: turn_end\ndata: {"type":"turn_end"}\n\n')
        self.wfile.flush()
        self.close_connection = True

http.server.ThreadingHTTPServer(('127.0.0.1', port), H).serve_forever()
PY
python3 "$WORK/bff.py" "$BFF_PORT" &
BFF_PID=$!
disown "$BFF_PID" 2>/dev/null || true
for i in $(seq 1 30); do
    curl -sf "http://127.0.0.1:$BFF_PORT/healthz" >/dev/null 2>&1 && break
    sleep 1
done
curl -sf "http://127.0.0.1:$BFF_PORT/healthz" >/dev/null     || { echo "✗ stub BFF 未就绪" >&2; exit 1; }

python3 - <<PY
from pathlib import Path
src = Path('$ROOT/deploy/nginx/jujin.conf').read_text()
body = src.replace('listen 80;', 'listen $HTTP_PORT;')
body = body.replace('server 127.0.0.1:8081;', 'server 127.0.0.1:$BFF_PORT;')
body = body.replace('listen 443 ssl http2;', 'listen $HTTPS_PORT ssl http2;')
body = body.replace('server_name api.example.com;', 'server_name localhost;')
body = body.replace('/etc/nginx/tls/api.example.com.pem', '$WORK/nginx/tls/localhost.pem')
body = body.replace('/etc/nginx/tls/api.example.com.key', '$WORK/nginx/tls/localhost.key')
body = body.replace('/var/log/nginx/jujin.access.log', '$WORK/nginx/logs/access.log')
body = body.replace('/var/log/nginx/jujin.error.log', '$WORK/nginx/logs/error.log')
body = body.replace('/srv/jujin/frontend', '$WORK/nginx/frontend')
conf = ('pid $WORK/nginx/nginx.pid;\nerror_log $WORK/nginx/logs/error.log;\n'
        'worker_processes 1;\nevents { worker_connections 128; }\nhttp {\n'
        'access_log $WORK/nginx/logs/access.log;\n' + body + '\n}\n')
Path('$WORK/nginx/nginx.conf').write_text(conf)
PY

# 生产配置用 `listen ... ssl http2`，nginx 1.24 与 1.25+ 都可直接装载，无需降级改写。
"$NGINX" -t -p "$WORK/nginx" -c "$WORK/nginx/nginx.conf"
"$NGINX" -p "$WORK/nginx" -c "$WORK/nginx/nginx.conf"
NGINX_STARTED=1
for i in $(seq 1 20); do
    curl -skf "https://127.0.0.1:$HTTPS_PORT/healthz" >/dev/null 2>&1 && break
    sleep 1
done

BASE_HTTP="http://127.0.0.1:$HTTP_PORT"
BASE_HTTPS="https://127.0.0.1:$HTTPS_PORT"

# 1) HTTP → HTTPS 301
[ "$(curl -s -o /dev/null -w '%{http_code}' "$BASE_HTTP/healthz")" = "301" ] \
    || { echo "✗ HTTP 未 301 到 HTTPS" >&2; exit 1; }

# 2) 基础入口：healthz / readyz / meta（断言 stub 特征 body，防止代理到错误上游）
[ "$(curl -sk -o /dev/null -w '%{http_code}' "$BASE_HTTPS/healthz")" = "200" ] \
    || { echo "✗ HTTPS /healthz 未返回 200" >&2; exit 1; }
curl -sk "$BASE_HTTPS/healthz" | grep -q '"status": "ok"' \
    || { echo "✗ /healthz body 不是 stub 特征" >&2; exit 1; }
[ "$(curl -sk -o /dev/null -w '%{http_code}' "$BASE_HTTPS/readyz")" = "200" ] \
    || { echo "✗ HTTPS /readyz 未返回 200" >&2; exit 1; }
curl -sk "$BASE_HTTPS/readyz" | grep -q '"status": "ready"' \
    || { echo "✗ /readyz body 不是 stub 特征" >&2; exit 1; }
[ "$(curl -sk -o /dev/null -w '%{http_code}' "$BASE_HTTPS/meta")" = "200" ] \
    || { echo "✗ HTTPS /meta 未返回 200" >&2; exit 1; }
curl -sk "$BASE_HTTPS/meta" | grep -q '"apiBase": "/bff/v1"' \
    || { echo "✗ /meta body 不是 stub 特征" >&2; exit 1; }
[ "$(curl -sk -o /dev/null -w '%{http_code}' "$BASE_HTTPS/meta/health")" = "404" ] \
    || { echo "✗ /meta/health 未固定 404（可能落到 SPA）" >&2; exit 1; }

# 3) 内部接口不暴露
[ "$(curl -sk -o /dev/null -w '%{http_code}' "$BASE_HTTPS/internal/v1/chat")" = "404" ] \
    || { echo "✗ /internal 未暴露为 404" >&2; exit 1; }

# 4) 新普通 API 前缀可代理（含支付回调）
[ "$(curl -sk -o /dev/null -w '%{http_code}' "$BASE_HTTPS/bff/v1/ping")" = "200" ] \
    || { echo "✗ /bff/v1/ 普通 API 未代理到 BFF" >&2; exit 1; }
curl -sk "$BASE_HTTPS/bff/v1/ping" | grep -q '"pong": true' \
    || { echo "✗ /bff/v1/ping body 不是 stub 特征" >&2; exit 1; }
[ "$(curl -sk -o /dev/null -w '%{http_code}' -X POST "$BASE_HTTPS/bff/v1/payments/callback" \
    -H 'Content-Type: application/json' -d '{}')" = "204" ] \
    || { echo "✗ 支付回调未按普通 API 代理（期望 204）" >&2; exit 1; }

# 4b) HTTP/2：本机 curl 支持 h2，入口必须协商到 HTTP/2
[ "$(curl --http2 -sk -o /dev/null -w '%{http_version}' "$BASE_HTTPS/healthz")" = "2" ] \
    || { echo "✗ HTTPS 入口未协商 HTTP/2" >&2; exit 1; }

# 5) 旧 /v1/ 已下线：不再代理，明确 404（含 /bff/v1 前缀本身）
[ "$(curl -sk -o /dev/null -w '%{http_code}' "$BASE_HTTPS/bff/v1")" = "404" ] \
    || { echo "✗ /bff/v1 前缀本身未固定 404" >&2; exit 1; }
[ "$(curl -sk -o /dev/null -w '%{http_code}' "$BASE_HTTPS/internal")" = "404" ] \
    || { echo "✗ /internal 未固定 404" >&2; exit 1; }
[ "$(curl -sk -o /dev/null -w '%{http_code}' -X POST "$BASE_HTTPS/v1/chat" -H 'Content-Type: application/json' -d '{}')" = "404" ] \
    || { echo "✗ 旧 /v1/chat 仍被代理（应为 404）" >&2; exit 1; }
[ "$(curl -sk -o /dev/null -w '%{http_code}' "$BASE_HTTPS/v1/auth/me")" = "404" ] \
    || { echo "✗ 旧 /v1/ 前缀仍被代理（应为 404）" >&2; exit 1; }

# 6) SSE 头：text/event-stream + x-accel-buffering: no
SSE_HEADERS="$WORK/sse-headers.txt"
curl -sk -D "$SSE_HEADERS" -o /dev/null --max-time 10 -X POST "$BASE_HTTPS/bff/v1/chat/stream" \
    -H 'Accept: text/event-stream' -H 'Content-Type: application/json' -d '{}' \
    || { echo "✗ SSE 请求失败" >&2; exit 1; }
grep -qi 'content-type: *text/event-stream' "$SSE_HEADERS" \
    || { echo "✗ SSE 缺少 content-type: text/event-stream" >&2; exit 1; }
grep -qi 'x-accel-buffering: *no' "$SSE_HEADERS" \
    || { echo "✗ /bff/v1/chat/stream 缺少 x-accel-buffering: no" >&2; exit 1; }

# 7) SSE 必须是逐帧到达（stub 分两次 flush，间隔 0.5s）；Nginx 缓冲会让两帧同时到。
python3 - "$HTTPS_PORT" <<'PY'
import http.client, ssl, sys, time

port = int(sys.argv[1])
ctx = ssl._create_unverified_context()
conn = http.client.HTTPSConnection('127.0.0.1', port, context=ctx, timeout=15)
t0 = time.time()
conn.request('POST', '/bff/v1/chat/stream', body='{}',
             headers={'Accept': 'text/event-stream',
                      'Content-Type': 'application/json',
                      'Content-Length': '2'})
resp = conn.getresponse()
if resp.status != 200:
    sys.exit(f'✗ SSE 状态 {resp.status}')
stamps = []
while True:
    line = resp.readline()
    if not line:
        break
    if line.startswith(b'data:'):
        stamps.append(time.time() - t0)
conn.close()
if len(stamps) < 2:
    sys.exit(f'✗ SSE 只收到 {len(stamps)} 个 data 帧（期望 2）')
gap = stamps[-1] - stamps[0]
if gap < 0.3:
    sys.exit(f'✗ SSE 两帧间隔仅 {gap:.3f}s，疑似被 Nginx 缓冲后一次性返回')
print(f'✓ SSE 分帧到达：{len(stamps)} 帧，间隔 {gap:.3f}s')
PY

# 8) 会话事件 SSE：不得落到 SPA，必须 no-buffer + 事件流
EVENTS_HEADERS="$WORK/events-headers.txt"
EVENTS_BODY="$WORK/events-body.txt"
curl -sk -D "$EVENTS_HEADERS" -o "$EVENTS_BODY" --max-time 10 \
    "$BASE_HTTPS/bff/v1/sessions/smoke/events" \
    || { echo "✗ 会话 events 请求失败" >&2; exit 1; }
grep -qi '^HTTP/[0-9.]* 200' "$EVENTS_HEADERS" \
    || { echo "✗ /bff/v1/sessions/{id}/events 未返回 200" >&2; exit 1; }
grep -qi 'content-type: *text/event-stream' "$EVENTS_HEADERS" \
    || { echo "✗ 会话 events 缺少 content-type: text/event-stream" >&2; exit 1; }
grep -qi 'x-accel-buffering: *no' "$EVENTS_HEADERS" \
    || { echo "✗ 会话 events 缺少 x-accel-buffering: no" >&2; exit 1; }
grep -q '^event: ' "$EVENTS_BODY" \
    || { echo "✗ 会话 events body 不是事件流" >&2; exit 1; }
grep -qi '<html' "$EVENTS_BODY" \
    && { echo "✗ 会话 events 落到 SPA（返回 HTML）" >&2; exit 1; }

echo "✓ nginx smoke 通过（301 / health / readyz / meta 特征 body / HTTP2 / meta+internal+bff/v1 404 / 回调 204 / /bff/v1 前缀 / 旧 /v1 404 / 聊天 SSE 分帧 / 会话 events SSE）"
