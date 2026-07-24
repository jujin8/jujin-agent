#!/bin/bash
# jujin-agent — 生产启停脚本
# 用法: jujin-agent.sh {start|stop|restart|status|log}
#
# 部署 jar 路径: ~/.jujin-agent/jujin-agent.jar
# PID 文件:       ~/.jujin-agent/runtime/agent.pid
# 日志:           ~/.jujin-agent/logs/stdout.log

set -e

DATA_DIR="$HOME/.jujin-agent"
JAR="$DATA_DIR/jujin-agent.jar"
PID_FILE="$DATA_DIR/runtime/agent.pid"
LOG_DIR="$DATA_DIR/logs"

running() {
    [ -f "$PID_FILE" ] && kill -0 "$(cat "$PID_FILE")" 2>/dev/null
}

health() {
    curl -sf http://localhost:8080/healthz >/dev/null 2>&1
}

cmd_start() {
    if running && health; then
        echo "jujin-agent 已在运行 (PID $(cat "$PID_FILE"))"
        return 0
    fi
    [ -f "$JAR" ] || { echo "错误: $JAR 不存在，请先构建部署"; exit 1; }

    rm -f "$DATA_DIR/store/fundamentals.lock.db"
    mkdir -p "$LOG_DIR"

    echo -n "启动 jujin-agent ... "
    nohup java -jar "$JAR" > "$LOG_DIR/stdout.log" 2>&1 &

    for i in $(seq 1 30); do
        sleep 1
        if health; then
            echo "完成 (PID $(cat "$PID_FILE" 2>/dev/null || echo $!))"
            return 0
        fi
    done
    echo "失败：30s 未就绪"
    return 1
}

cmd_stop() {
    if ! running; then
        echo "jujin-agent 未运行"
        rm -f "$PID_FILE"
        return 0
    fi
    local pid=$(cat "$PID_FILE")
    echo -n "停止 jujin-agent (PID $pid) ... "
    kill "$pid" 2>/dev/null || true
    for i in $(seq 1 15); do
        running || { echo "完成"; rm -f "$PID_FILE"; return 0; }
        sleep 1
    done
    echo -n "强制终止 ... "
    kill -9 "$pid" 2>/dev/null || true
    rm -f "$PID_FILE"
    echo "完成"
}

cmd_restart() { cmd_stop; sleep 1; cmd_start; }

cmd_status() {
    if running; then
        echo "jujin-agent 运行中 (PID $(cat "$PID_FILE"))"
        health && echo "健康: ok" || echo "健康: 异常"
        curl -sf http://localhost:8080/api/scheduler | python3 -m json.tool 2>/dev/null || true
    else
        echo "jujin-agent 已停止"
    fi
}

cmd_log() { tail -f "$LOG_DIR/agent.log"; }

case "${1:-}" in
    start)   cmd_start ;;
    stop)    cmd_stop ;;
    restart) cmd_restart ;;
    status)  cmd_status ;;
    log)     cmd_log ;;
    *)
        echo "用法: $0 {start|stop|restart|status|log}"
        exit 1
        ;;
esac
