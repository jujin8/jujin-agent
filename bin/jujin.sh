#!/bin/bash
# jujin-agent 开发模式后端管理（exec:java，非 uber-jar）
# Usage: bin/jujin.sh {start|stop|restart|status}
# start 会先 install 依赖模块（data/quant/assess/abilities/harness/app），再以 exec:java 启动并等待健康。
set -e

APP_DIR="$(cd "$(dirname "$0")/.." && pwd)"
# 端口以应用配置为准（freeway.http.server.port），脚本只负责探活；
# 显式 PORT 仍然优先。否则会出现"脚本探 8080、应用听 8081"的假超时。
# 配置跟随私有根：设置 JJ_HOME 时读 $JJ_HOME/config.json，不能仍读旧家目录。
JJ_CONFIG="${JJ_HOME:-$HOME/.jujin-agent}/config.json"
PORT_FROM_CONFIG="$(JJ_CONFIG="$JJ_CONFIG" python3 -c 'import json,os;d=json.load(open(os.path.expanduser(os.environ["JJ_CONFIG"])));print(d.get("freeway",{}).get("http",{}).get("server",{}).get("port",""))' 2>/dev/null || true)"
PORT="${PORT:-${PORT_FROM_CONFIG:-8080}}"
LOG="$APP_DIR/logs/backend-dev.log"
PID_FILE="$APP_DIR/logs/backend-dev.pid"
DEV_LOCK_DIR="$APP_DIR/logs/.jujin-dev.lock"
MAIN_CLASS=com.jujin.agent.local.AgentApp
FRONTEND_DIST="$APP_DIR/jujin-webui/dist"
FRONTEND_TARGET="$APP_DIR/jujin-local/local-app/target/classes/frontend"

# ── 公开数据根（开发环境）─────────────────────────────────────
# exec:java 的程序根是仓库根；不设 JJ_DATA 时公开数据会落在 <repo>/data，
# 看不到真实行情，也没有 market/stocks.jsonl（实体链接要用）。
# 约定：数据仓与代码仓同级（本机 = /Users/dzb/Projects/jujin-agent-data/data）。
SIBLING_DATA="$(cd "$APP_DIR/.." && pwd)/jujin-agent-data/data"
if [ -z "${JJ_DATA:-}" ] \
   && { [ -f "$SIBLING_DATA/.jujin-data-root" ] || [ -f "$SIBLING_DATA/quote.db" ]; }; then
    JJ_DATA="$SIBLING_DATA"
fi
if [ -n "${JJ_DATA:-}" ]; then export JJ_DATA; fi

require_data_root() {
    if [ -n "${JJ_DATA:-}" ]; then
        echo "==> JJ_DATA=$JJ_DATA"
        return 0
    fi
    echo "ERROR: 未找到已初始化的公开数据根（期望 ${SIBLING_DATA}）" >&2
    echo "       生产 uber-jar（bin/jujin-agent.sh）会自动初始化数据根；开发态请用" >&2
    echo "       JJ_DATA=<数据根> 指定，或设 JJ_ALLOW_DEV_DATA=1 使用空 dev 数据" >&2
    if [ "${JJ_ALLOW_DEV_DATA:-0}" = "1" ]; then
        echo "WARN: 按 JJ_ALLOW_DEV_DATA=1 使用 dev 数据根（$APP_DIR/data）" >&2
        return 0
    fi
    return 1
}

health() {
    [ "$(curl -s -m 2 -o /dev/null -w "%{http_code}" "http://localhost:$PORT/healthz" 2>/dev/null)" = "200" ]
}

setup_hint() {
    echo "Web UI: http://127.0.0.1:$PORT"
    echo "首次使用请打开 http://127.0.0.1:$PORT/setup（或 bin/tui.sh 后输入 /setup）"
    if [ "${OPEN_BROWSER:-0}" = "1" ] && [ -t 1 ]; then
        if command -v open >/dev/null 2>&1; then
            open "http://127.0.0.1:$PORT/setup" >/dev/null 2>&1 || true
        elif command -v xdg-open >/dev/null 2>&1; then
            xdg-open "http://127.0.0.1:$PORT/setup" >/dev/null 2>&1 || true
        fi
    fi
}

cmd_build() {
    # -am 按 app 的依赖闭包构建：手写模块清单漏过 ledger/judgment（2026-11-11 实测直接 build 失败）
    echo "==> mvn -pl jujin-local/local-app -am install -DskipTests -DskipFrontend=true"
    (cd "$APP_DIR" && mvn -pl jujin-local/local-app -am install -DskipTests -DskipFrontend=true -q)
}

ensure_frontend() {
    # cmd_build 固定 -DskipFrontend=true（开发迭代快）；若 target 里没有前端，
    # 单端口页面会静默变成 404 "frontend not built"。有 dist 就直接嵌入，
    # 没有就明确提示，不再让启动看起来成功、页面却是空的。
    if [ -f "$FRONTEND_TARGET/index.html" ]; then
        return 0
    fi
    if [ -f "$FRONTEND_DIST/index.html" ]; then
        mkdir -p "$FRONTEND_TARGET"
        cp -R "$FRONTEND_DIST/." "$FRONTEND_TARGET/"
        echo "==> 前端产物已从 dist 嵌入 target/classes/frontend"
        return 0
    fi
    echo "WARN: 未找到前端产物 $FRONTEND_TARGET/index.html" >&2
    echo "      当前启动后单端口页面会返回 404；需要页面请先运行：" >&2
    echo "      (cd $APP_DIR && mvn -pl jujin-local/local-app -am install -DskipTests)" >&2
    return 0
}

# 只认本仓库 cwd 下启动的 dev AgentApp 进程，绝不全局 pkill 其它 worktree 的后端。
is_dev_pid() {
    local pid="${1:-}"
    [ -n "$pid" ] || return 1
    kill -0 "$pid" 2>/dev/null || return 1
    local cmd
    cmd="$(ps -p "$pid" -o command= 2>/dev/null || true)"
    case "$cmd" in
        *"com.jujin.agent.local.AgentApp"*) ;;
        *) return 1 ;;
    esac
    if command -v lsof >/dev/null 2>&1; then
        local cwd
        cwd="$(lsof -a -p "$pid" -d cwd -Fn 2>/dev/null | sed -n 's/^n//p' | head -1 || true)"
        [ "$cwd" = "$APP_DIR" ] || return 1
    fi
    return 0
}

dev_pid() {
    local pid=""
    if [ -f "$PID_FILE" ]; then
        pid="$(tr -dc '0-9' < "$PID_FILE" 2>/dev/null | head -c 20 || true)"
        if is_dev_pid "$pid"; then echo "$pid"; return 0; fi
        rm -f "$PID_FILE"
    fi
    if command -v lsof >/dev/null 2>&1; then
        for pid in $(lsof -tiTCP:"$PORT" -sTCP:LISTEN 2>/dev/null || true); do
            if is_dev_pid "$pid"; then echo "$pid"; return 0; fi
        done
    fi
    return 1
}

DEV_LOCK_HELD=0
release_dev_lock() {
    if [ "${DEV_LOCK_HELD:-0}" = "1" ]; then
        rm -rf "$DEV_LOCK_DIR"
        DEV_LOCK_HELD=0
    fi
}
trap release_dev_lock EXIT
with_dev_lock() {
    mkdir -p "$APP_DIR/logs"
    local tries=0
    while ! mkdir "$DEV_LOCK_DIR" 2>/dev/null; do
        local owner=""
        if [ -f "$DEV_LOCK_DIR/pid" ]; then
            owner="$(tr -dc '0-9' < "$DEV_LOCK_DIR/pid" 2>/dev/null || true)"
            if [ -n "$owner" ] && ! kill -0 "$owner" 2>/dev/null; then
                rm -rf "$DEV_LOCK_DIR"
                continue
            fi
        fi
        tries=$((tries + 1))
        if [ "$tries" -ge 120 ]; then
            echo "ERROR: 另一个启停操作正在进行（lock $DEV_LOCK_DIR）" >&2
            return 1
        fi
        sleep 1
    done
    echo "$$" > "$DEV_LOCK_DIR/pid"
    DEV_LOCK_HELD=1
    "$@"
    local rc=$?
    release_dev_lock
    return $rc
}

cmd_start() {
    local existing
    existing="$(dev_pid || true)"
    if [ -n "$existing" ]; then
        echo "backend already running on :$PORT (PID $existing)"
        setup_hint
        return 0
    fi
    if health; then
        echo "ERROR: :$PORT 上已有健康后端，但不是本仓库 PID 文件记录的进程（拒绝覆盖）" >&2
        return 1
    fi
    require_data_root || return 1
    cmd_build
    ensure_frontend
    mkdir -p "$APP_DIR/logs"
    echo "==> starting: mvn -pl jujin-local/local-app exec:java -Dexec.mainClass=$MAIN_CLASS"
    (cd "$APP_DIR" && exec nohup mvn -pl jujin-local/local-app exec:java -Dexec.mainClass="$MAIN_CLASS" > "$LOG" 2>&1) &
    local pid=$!
    echo "$pid" > "$PID_FILE"
    for i in $(seq 1 60); do
        sleep 2
        if ! kill -0 "$pid" 2>/dev/null; then
            echo "ERROR: backend exited during startup (log: $LOG)" >&2
            rm -f "$PID_FILE"
            tail -20 "$LOG" || true
            return 1
        fi
        if health; then
            echo "backend up after $((i * 2))s (log: $LOG)"
            setup_hint
            return 0
        fi
    done
    echo "ERROR: backend did not become healthy within 120s (log: $LOG)"
    # 回收启动失败的 Maven/子 JVM，避免留下孤儿进程占端口/锁库。
    pkill -P "$pid" 2>/dev/null || true
    kill "$pid" 2>/dev/null || true
    wait "$pid" 2>/dev/null || true
    rm -f "$PID_FILE"
    tail -20 "$LOG" || true
    return 1
}

cmd_stop() {
    local pid
    pid="$(dev_pid || true)"
    if [ -z "$pid" ]; then
        echo "backend not running"
        rm -f "$PID_FILE"
        return 0
    fi
    kill "$pid" 2>/dev/null || true
    for _ in $(seq 1 15); do
        is_dev_pid "$pid" || { rm -f "$PID_FILE"; echo "backend stopped"; return 0; }
        sleep 1
    done
    pkill -P "$pid" 2>/dev/null || true
    kill -9 "$pid" 2>/dev/null || true
    rm -f "$PID_FILE"
    echo "backend stopped"
}

cmd_restart() {
    cmd_stop
    sleep 1
    cmd_start
}

case "${1:-}" in
    start)   with_dev_lock cmd_start ;;
    stop)    with_dev_lock cmd_stop ;;
    restart) with_dev_lock cmd_restart ;;
    status)
        if health; then echo "backend running on :$PORT"; else echo "backend stopped"; fi
        echo "data root: ${JJ_DATA:-<unset: dev data>}"
        ;;
    *)
        echo "Usage: $0 {start|stop|restart|status}"
        exit 1
        ;;
esac
