#!/bin/bash
# jujin-agent — 生产启停脚本（uber-jar 守护）
# 用法: jujin-agent.sh {start [port] | stop | restart [port] | status | log | build | rebuild}
#
#   jujin-agent.sh start        # 默认 8080
#   jujin-agent.sh start 0      # 随机端口
#   jujin-agent.sh start 9090   # 指定端口
#   jujin-agent.sh build        # 增量构建并部署 jar
#   jujin-agent.sh rebuild      # clean 全量构建并部署 jar
#   jujin-agent.sh tui [port]   # 连本机已运行的 agent，进终端界面
#
# 部署 jar:  ~/.jujin-agent/bin/jujin-agent.jar
# PID/端口:  ~/.jujin-agent/runtime/agent.pid (格式: PID:PORT)

set -e

APP_DIR="$(cd "$(dirname "$0")/.." && pwd)"
DATA_DIR="$HOME/.jujin-agent"
JAR="$DATA_DIR/bin/jujin-agent.jar"
SRC_JAR="$APP_DIR/jujin-agent-app/target/jujin-agent.jar"
PID_FILE="$DATA_DIR/runtime/agent.pid"
PORT_FILE="$DATA_DIR/runtime/agent.port"
LOG_DIR="$DATA_DIR/logs"
STDOUT="$LOG_DIR/stdout.log"

default_port() { echo "${1:-8080}"; }

# 终端界面：连**已运行**的 agent（不自己起服务）
tui() {
    local port
    port="$(default_port "$1")"
    if [ -f "$PORT_FILE" ]; then port="$(cat "$PORT_FILE")"; fi
    if ! running; then
        echo "agent 未运行 —— 先执行: $0 start" >&2
        echo "（TUI 是客户端，它不会替你启动服务）" >&2
        exit 1
    fi
    exec java -cp "$JAR" com.jujin.agent.cli.TuiMain \
        --base "http://127.0.0.1:$port" --account local
}

running() {
    [ -f "$PID_FILE" ] && kill -0 "$(cat "$PID_FILE" | cut -d: -f1)" 2>/dev/null
}

agent_port() {
    if [ -f "$PORT_FILE" ]; then
        cat "$PORT_FILE"
    else
        echo "8080"
    fi
}

health() {
    local port=$(agent_port)
    curl -sf "http://localhost:$port/healthz" >/dev/null 2>&1
}

# ── 构建 ──────────────────────────────────────────────

deploy_jar() {
    mkdir -p "$DATA_DIR/bin"
    cp "$SRC_JAR" "$JAR"
    echo "jar 已部署到 $JAR"
}

src_available() {
    [ -f "$SRC_JAR" ]
}

cmd_build() {
    if ! src_available; then
        echo "生产模式（无源码目录）：build 不可用，请在源码目录运行 bin/jujin-agent.sh build"
        return 0
    fi
    if [ ! -f "$JAR" ] || [ "$SRC_JAR" -nt "$JAR" ]; then
        echo "构建 jujin-agent ..."
        (cd "$APP_DIR" && mvn -pl jujin-agent-app package -DskipTests -q)
        deploy_jar
    else
        echo "jar 已是最新，无需构建"
    fi
}

cmd_rebuild() {
    if ! src_available; then
        echo "生产模式（无源码目录）：rebuild 不可用，请在源码目录运行 bin/jujin-agent.sh rebuild"
        return 0
    fi
    echo "全量构建 jujin-agent ..."
    if (cd "$APP_DIR" && mvn clean package -DskipTests -q); then
        deploy_jar
    else
        echo "构建失败"
        exit 1
    fi
}

# ── 启停 ──────────────────────────────────────────────

cmd_start() {
    local port=$(default_port "$1")

    if running && health; then
        echo "jujin-agent 已在运行 (PID $(cat "$PID_FILE"))"
        return 0
    fi
    [ -f "$JAR" ] || { echo "错误: $JAR 不存在，请先 jujin-agent.sh build"; exit 1; }

    rm -f "$DATA_DIR/store/fundamentals.lock.db"
    mkdir -p "$LOG_DIR"

    echo -n "启动 jujin-agent (端口 $port) ... "
    nohup java -Dfreeway.http.server.port="$port" -jar "$JAR" > "$STDOUT" 2>&1 &
    local pid=$!

    # 随机端口: 从启动日志中解析实际端口
    if [ "$port" = "0" ]; then
        for i in $(seq 1 30); do
            sleep 1
            local found=$(grep -o "Freeway HTTP engine.*started on 127\.0\.0\.1:[0-9]*" "$STDOUT" 2>/dev/null | grep -o "[0-9]*$" || true)
            if [ -n "$found" ]; then
                port="$found"
                echo "$port" > "$PORT_FILE"
                echo -n "(分配端口 $port) "
                break
            fi
        done
        [ "$port" = "0" ] && { echo "失败：30s 内未检测到端口"; return 1; }
    else
        echo "$port" > "$PORT_FILE"
    fi

    echo "$pid:$port" > "$PID_FILE"

    for i in $(seq 1 30); do
        sleep 1
        if health; then
            echo "完成 → http://localhost:$port"
            return 0
        fi
    done
    echo "失败：30s 未就绪"
    return 1
}

cmd_stop() {
    if ! running; then
        echo "jujin-agent 未运行"
        rm -f "$PID_FILE" "$PORT_FILE"
        return 0
    fi
    local raw=$(cat "$PID_FILE")
    local pid="${raw%%:*}"
    echo -n "停止 jujin-agent (PID $pid) ... "
    kill "$pid" 2>/dev/null || true
    for i in $(seq 1 15); do
        running || { echo "完成"; rm -f "$PID_FILE" "$PORT_FILE"; return 0; }
        sleep 1
    done
    echo -n "强制终止 ... "
    kill -9 "$pid" 2>/dev/null || true
    rm -f "$PID_FILE" "$PORT_FILE"
    echo "完成"
}

cmd_restart() { cmd_stop; sleep 1; cmd_start "$1"; }

cmd_status() {
    if running; then
        local raw=$(cat "$PID_FILE")
        local pid="${raw%%:*}"
        local port=$(agent_port)
        echo "jujin-agent 运行中 | PID: $pid | 端口: $port"
        health && echo "健康: ok" || echo "健康: 异常"
        if command -v python3 >/dev/null 2>&1; then
            curl -sf "http://localhost:$port/api/scheduler" | python3 -m json.tool 2>/dev/null || true
        else
            curl -sf "http://localhost:$port/api/scheduler" 2>/dev/null || true
            echo
        fi
    else
        echo "jujin-agent 已停止"
    fi
}

cmd_log() { tail -f "$STDOUT"; }

case "${1:-}" in
    tui) shift; tui "${1:-}" ;;
    start)   cmd_start "$2" ;;
    stop)    cmd_stop ;;
    restart) cmd_restart "$2" ;;
    status)  cmd_status ;;
    log)     cmd_log ;;
    build)   cmd_build ;;
    rebuild) cmd_rebuild ;;
    *)
        echo "用法: $0 {start [port] | stop | restart [port] | status | log | build | rebuild}"
        echo ""
        echo "  start [port]   启动（默认 :8080，0 = 随机端口）"
        echo "  stop           停止"
        echo "  restart [port] 重启"
        echo "  status         状态 + 调度器"
        echo "  log            实时日志 (stdout.log)"
        echo "  build          增量构建并部署 jar"
        echo "  rebuild        clean 全量构建并部署 jar"
        exit 1
        ;;
esac
