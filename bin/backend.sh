#!/bin/bash
# jujin-agent 开发模式后端管理（exec:java，非 uber-jar）
# Usage: bin/backend.sh {start|stop|restart|status}
# start 会先 install 依赖模块（data/quant/assess/abilities/harness/app），再以 exec:java 启动并等待健康。
set -e

APP_DIR="$(cd "$(dirname "$0")/.." && pwd)"
PORT="${PORT:-8080}"
LOG="$APP_DIR/logs/backend-dev.log"
MAIN_CLASS=com.jujin.agent.app.AgentApp

health() {
    [ "$(curl -s -m 2 -o /dev/null -w "%{http_code}" "http://localhost:$PORT/healthz" 2>/dev/null)" = "200" ]
}

cmd_build() {
    echo "==> mvn -pl jujin-agent-runtime,jujin-agent-effects,jujin-agent-storage,jujin-agent-session,jujin-agent-indicators,jujin-agent-content,jujin-agent-market,jujin-agent-account,jujin-agent-quant,jujin-agent-assess,jujin-agent-abilities,jujin-agent-harness,jujin-agent-app install -DskipTests"
    (cd "$APP_DIR" && mvn -pl jujin-agent-runtime,jujin-agent-effects,jujin-agent-storage,jujin-agent-session,jujin-agent-indicators,jujin-agent-content,jujin-agent-market,jujin-agent-account,jujin-agent-quant,jujin-agent-assess,jujin-agent-abilities,jujin-agent-harness,jujin-agent-app install -DskipTests -q)
}

cmd_start() {
    if health; then
        echo "backend already running on :$PORT"
        return 0
    fi
    cmd_build
    pkill -f "freeway.*exec:java\|com.jujin.agent" 2>/dev/null || true # 只杀本项目（旧写法杀全机任何 maven exec:java） 2>/dev/null || true
    sleep 2
    mkdir -p "$APP_DIR/logs"
    echo "==> starting: mvn -pl jujin-agent-app exec:java -Dexec.mainClass=$MAIN_CLASS"
    nohup mvn -pl jujin-agent-app exec:java -Dexec.mainClass="$MAIN_CLASS" > "$LOG" 2>&1 &
    for i in $(seq 1 60); do
        sleep 2
        if health; then
            echo "backend up after $((i * 2))s (log: $LOG)"
            return 0
        fi
    done
    echo "ERROR: backend did not become healthy within 120s (log: $LOG)"
    tail -20 "$LOG" || true
    return 1
}

cmd_stop() {
    pkill -f "exec:java" 2>/dev/null && echo "backend stopped" || echo "backend not running"
}

cmd_restart() {
    cmd_stop
    sleep 3
    cmd_start
}

case "${1:-}" in
    start)   cmd_start ;;
    stop)    cmd_stop ;;
    restart) cmd_restart ;;
    status)
        if health; then echo "backend running on :$PORT"; else echo "backend stopped"; fi
        ;;
    *)
        echo "Usage: $0 {start|stop|restart|status}"
        exit 1
        ;;
esac