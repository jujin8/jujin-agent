#!/bin/bash
# jujin-agent — 生产启停脚本
# 用法: jujin-agent.sh {start [port] | stop | restart [port] | status | log}
#
#   jujin-agent.sh start        # 默认 8080
#   jujin-agent.sh start 0      # 随机端口
#   jujin-agent.sh start 9090   # 指定端口
#
# 部署 jar:  ~/.jujin-agent/bin/jujin-agent.jar
# PID/端口:  ~/.jujin-agent/runtime/agent.pid (格式: PID:PORT)

set -e

DATA_DIR="$HOME/.jujin-agent"
JAR="$DATA_DIR/bin/jujin-agent.jar"
PID_FILE="$DATA_DIR/runtime/agent.pid"
PORT_FILE="$DATA_DIR/runtime/agent.port"
LOG_DIR="$DATA_DIR/logs"
STDOUT="$LOG_DIR/stdout.log"

default_port() { echo "${1:-8080}"; }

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

cmd_start() {
    local port=$(default_port "$1")

    if running && health; then
        echo "jujin-agent 已在运行 (PID $(cat "$PID_FILE"))"
        return 0
    fi
    [ -f "$JAR" ] || { echo "错误: $JAR 不存在，请先构建部署"; exit 1; }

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
        curl -sf "http://localhost:$port/api/scheduler" | python3 -m json.tool 2>/dev/null || true
    else
        echo "jujin-agent 已停止"
    fi
}

cmd_log() { tail -f "$LOG_DIR/agent.log"; }

case "${1:-}" in
    start)   cmd_start "$2" ;;
    stop)    cmd_stop ;;
    restart) cmd_restart "$2" ;;
    status)  cmd_status ;;
    log)     cmd_log ;;
    *)
        echo "用法: $0 {start [port] | stop | restart [port] | status | log}"
        echo ""
        echo "  start [port]  启动（默认 :8080，0 = 随机端口）"
        echo "  stop          停止"
        echo "  restart [port] 重启"
        echo "  status        状态 + 调度器"
        echo "  log           实时日志"
        exit 1
        ;;
esac
