#!/usr/bin/env bash
# Nginx 生产配置冒烟：临时证书 + stub BFF，验证 301/health/内部接口/SSE 头。
# 用法：bash scripts/smoke-nginx.sh
# 依赖：nginx、openssl、curl、python3。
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
cat > "$WORK/bff.py" <<'PY'
import http.server, json, sys
port = int(sys.argv[1])
class H(http.server.BaseHTTPRequestHandler):
    def log_message(self, *a): pass
    def do_GET(self):
        if self.path.startswith('/healthz'):
            b = b'{"status":"ok"}'
            self.send_response(200); self.send_header('Content-Type','application/json')
            self.send_header('Content-Length', str(len(b))); self.end_headers(); self.wfile.write(b)
        else:
            self.send_response(404); self.end_headers()
    def do_POST(self):
        if self.path.startswith('/v1/chat'):
            body = b'event: turn_end\ndata: {"type":"turn_end"}\n\n'
            self.send_response(200); self.send_header('Content-Type','text/event-stream')
            self.send_header('Cache-Control','no-cache'); self.end_headers(); self.wfile.write(body); self.wfile.flush()
        else:
            self.send_response(404); self.end_headers()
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
body = body.replace('listen 443 ssl;', 'listen $HTTPS_PORT ssl;')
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

# Ubuntu 24.04 自带 nginx 1.24 不认 `http2 on`（1.25.1+）；只为冒烟降级写法。
if ! "$NGINX" -t -p "$WORK/nginx" -c "$WORK/nginx/nginx.conf" >/dev/null 2>&1; then
    if grep -q 'http2 on;' "$WORK/nginx/nginx.conf"; then
        echo "! 当前 nginx 不支持 'http2 on'，冒烟改用 'listen ... http2'（生产建议 >=1.25.1）"
        sed -i.bak 's/    http2 on;//' "$WORK/nginx/nginx.conf"
        sed -i.bak "s/listen $HTTPS_PORT ssl;/listen $HTTPS_PORT ssl http2;/" "$WORK/nginx/nginx.conf"
    fi
fi
"$NGINX" -t -p "$WORK/nginx" -c "$WORK/nginx/nginx.conf"
"$NGINX" -p "$WORK/nginx" -c "$WORK/nginx/nginx.conf"
NGINX_STARTED=1
for i in $(seq 1 20); do
    curl -skf "https://127.0.0.1:$HTTPS_PORT/healthz" >/dev/null 2>&1 && break
    sleep 1
done

BASE_HTTP="http://127.0.0.1:$HTTP_PORT"
BASE_HTTPS="https://127.0.0.1:$HTTPS_PORT"
[ "$(curl -s -o /dev/null -w '%{http_code}' "$BASE_HTTP/healthz")" = "301" ] \
    || { echo "✗ HTTP 未 301 到 HTTPS" >&2; exit 1; }
[ "$(curl -sk -o /dev/null -w '%{http_code}' "$BASE_HTTPS/healthz")" = "200" ] \
    || { echo "✗ HTTPS /healthz 未返回 200" >&2; exit 1; }
[ "$(curl -sk -o /dev/null -w '%{http_code}' "$BASE_HTTPS/internal/v1/chat")" = "404" ] \
    || { echo "✗ /internal 未暴露为 404" >&2; exit 1; }
curl -sk -D - -o /dev/null -X POST "$BASE_HTTPS/v1/chat" \
    -H 'Accept: text/event-stream' -d '{}' | grep -qi 'x-accel-buffering: no' \
    || { echo "✗ /v1/chat 缺少 x-accel-buffering: no" >&2; exit 1; }

 echo "✓ nginx smoke 通过（301 / health / internal 404 / SSE no-buffer）"
