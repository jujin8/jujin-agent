#!/bin/bash
# jujin-agent daemon control
# Usage: bin/agent.sh {start|stop|restart|status|log|rebuild}
set -e

APP_DIR="$(cd "$(dirname "$0")/.." && pwd)"
DATA_DIR="$HOME/.jujin-agent"
PID_FILE="$DATA_DIR/runtime/agent.pid"
LOG_DIR="$DATA_DIR/logs"
JAR="$DATA_DIR/bin/jujin-agent.jar"

# ── helpers ──────────────────────────────────────────────

running() {
    [ -f "$PID_FILE" ] && kill -0 "$(cat "$PID_FILE")" 2>/dev/null
}

health() {
    local port="$(cat "$DATA_DIR/runtime/agent.port" 2>/dev/null || echo 8080)"
    curl -sf "http://localhost:$port/healthz" >/dev/null 2>&1
}

# ── build ────────────────────────────────────────────────

build() {
    local src="$APP_DIR/jujin-agent-app/target/jujin-agent.jar"
    if [ ! -f "$src" ]; then
        echo "Building ..."
        cd "$APP_DIR" && mvn -pl jujin-agent-app package -DskipTests -q
    fi
    if [ "$src" -nt "$JAR" ] || [ ! -f "$JAR" ]; then
        cp "$src" "$JAR"
        echo "jar deployed to $JAR"
    fi
}

# ── commands ─────────────────────────────────────────────

cmd_rebuild() {
    echo "Building ..."
    if cd "$APP_DIR" && mvn clean package -DskipTests -q 2>&1; then
        cp "$APP_DIR/jujin-agent-app/target/jujin-agent.jar" "$JAR"
        echo "Build successful, jar deployed to $JAR"
    else
        echo "Build failed"
        exit 1
    fi
}

cmd_start() {
    if running && health; then
        echo "agent already running (PID $(cat "$PID_FILE"))"
        return 0
    fi
    mkdir -p "$DATA_DIR"/{bin,runtime,logs,store,market,outputs}
    build
    rm -f "$DATA_DIR"/store/*.lock.db
    echo "Starting jujin-agent ..."
    nohup java -jar "$JAR" > "$LOG_DIR/stdout.log" 2>&1 &
    # Wait for health
    for i in $(seq 1 30); do
        sleep 1
        if health; then
            echo "Started (PID $(cat "$PID_FILE" 2>/dev/null || echo $!))"
            return 0
        fi
    done
    echo "ERROR: agent did not become healthy within 30s"
    return 1
}

cmd_stop() {
    if ! running; then
        echo "agent not running"
        rm -f "$PID_FILE"
        return 0
    fi
    local pid=$(cat "$PID_FILE")
    echo "Stopping agent (PID $pid) ..."
    kill "$pid" 2>/dev/null || true
    for i in $(seq 1 15); do
        running || { echo "Stopped"; rm -f "$PID_FILE"; return 0; }
        sleep 1
    done
    echo "Force killing ..."
    kill -9 "$pid" 2>/dev/null || true
    rm -f "$PID_FILE"
    echo "Stopped"
}

cmd_restart() {
    cmd_stop
    sleep 1
    cmd_start
}

cmd_status() {
    if running; then
        local pid=$(cat "$PID_FILE")
        echo "agent running (PID $pid)"
        if health; then
            echo "health: ok"
        else
            echo "health: degraded (port not responding)"
        fi
        # Show scheduler if available
        curl -sf http://localhost:8080/api/scheduler | python3 -m json.tool 2>/dev/null || true
    else
        echo "agent stopped"
        rm -f "$PID_FILE"
    fi
}

cmd_log() {
    tail -f "$LOG_DIR/agent.log"
}

# ── main ─────────────────────────────────────────────────

case "${1:-}" in
    start)    cmd_start ;;
    stop)     cmd_stop ;;
    restart)  cmd_restart ;;
    status)   cmd_status ;;
    log)      cmd_log ;;
    rebuild)  cmd_rebuild ;;
    *)
        echo "Usage: $0 {start|stop|restart|status|log|rebuild}"
        exit 1
        ;;
esac
