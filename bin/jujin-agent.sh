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
# 与 AgentApp / config.json 的根保持一致；只设 HOME 会让 JJ_HOME 用户状态分裂。
DATA_DIR="${JJ_HOME:-$HOME/.jujin-agent}"
JAR="$DATA_DIR/bin/jujin-agent.jar"
CLI_JAR="$DATA_DIR/bin/jujin-local-cli.jar"
SRC_JAR="$APP_DIR/jujin-local/local-app/target/jujin-agent.jar"
# App 自己写 runtime/agent.pid（纯 PID）；启动器用独立文件，避免格式互相覆盖。
LAUNCHER_PID_FILE="$DATA_DIR/runtime/agent.launcher.pid"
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
    local tui_jar="$CLI_JAR"
    [ -f "$tui_jar" ] || tui_jar="$(cli_src_jar)"
    if [ ! -f "$tui_jar" ]; then
        echo "错误: 未找到 jujin-local-cli jar —— 先执行: $0 build" >&2
        exit 1
    fi
    exec java --enable-native-access=ALL-UNNAMED -cp "$tui_jar" com.jujin.agent.cli.TuiMain \
        --base "http://127.0.0.1:$port" --account local
}

# pid 文件里的数字（文件不存在或内容非法时为空）。
pid_file_pid() {
    [ -f "$LAUNCHER_PID_FILE" ] || return 1
    cut -d: -f1 "$LAUNCHER_PID_FILE" 2>/dev/null | tr -dc '0-9' | head -c 20
}

# 只认命令行里带**本安装精确 jar 路径**的存活进程：不能只匹配 jujin-agent.jar，
# 否则其它工作树/发行包的 agent 会被本脚本接管并误杀。
is_agent_pid() {
    local pid="${1:-}"
    [ -n "$pid" ] || return 1
    kill -0 "$pid" 2>/dev/null || return 1
    local cmd
    cmd="$(ps -p "$pid" -o command= 2>/dev/null || true)"
    case "$cmd" in
        *"-jar $JAR"|*"-jar $JAR "*) return 0 ;;
    esac
    return 1
}

# 发现实际 PID：合法 pid 文件 → 监听端口 → pgrep；找到就回写 pid 文件。
find_agent_pid() {
    local pid port
    pid="$(pid_file_pid || true)"
    if [ -n "$pid" ]; then
        if is_agent_pid "$pid"; then
            echo "$pid"
            return 0
        fi
        rm -f "$LAUNCHER_PID_FILE"
    fi
    port="$(agent_port)"
    if command -v lsof >/dev/null 2>&1; then
        for pid in $(lsof -tiTCP:"$port" -sTCP:LISTEN 2>/dev/null || true); do
            if is_agent_pid "$pid"; then
                mkdir -p "$DATA_DIR/runtime" 2>/dev/null || true
                echo "$pid" > "$LAUNCHER_PID_FILE" 2>/dev/null || true
                echo "$pid"
                return 0
            fi
        done
    fi
    # 只按精确 `-jar $JAR` 扫描进程；不再用通用 jujin-agent.jar 兜底，避免误认/误杀别的安装。
    while IFS= read -r line; do
        pid="${line%% *}"
        [ -n "$pid" ] || continue
        if is_agent_pid "$pid"; then
            mkdir -p "$DATA_DIR/runtime" 2>/dev/null || true
            echo "$pid" > "$LAUNCHER_PID_FILE" 2>/dev/null || true
            echo "$pid"
            return 0
        fi
    done < <(ps -axo pid=,command= 2>/dev/null || true)
    return 1
}

running() {
    find_agent_pid >/dev/null 2>&1
}

agent_pid() {
    find_agent_pid 2>/dev/null || true
}

agent_port() {
    local p=""
    if [ -f "$PORT_FILE" ]; then
        p="$(tr -dc '0-9' < "$PORT_FILE" 2>/dev/null | head -c 5)"
    fi
    if [ -z "$p" ] && command -v lsof >/dev/null 2>&1; then
        local pid
        pid="$(pid_file_pid 2>/dev/null || true)"
        if [ -n "$pid" ] && is_agent_pid "$pid"; then
            p="$(lsof -nP -a -p "$pid" -iTCP -sTCP:LISTEN 2>/dev/null \
                | awk 'NR>1 {n=split($9,a,":"); if (n>1) {print a[n]; exit}}')"
            if [ -n "$p" ]; then
                mkdir -p "$DATA_DIR/runtime" 2>/dev/null || true
                echo "$p" > "$PORT_FILE" 2>/dev/null || true
            fi
        fi
    fi
    echo "${p:-8080}"
}

health() {
    local port=$(agent_port)
    curl -sf "http://localhost:$port/healthz" >/dev/null 2>&1
}

# ── 构建 ──────────────────────────────────────────────

cli_src_jar() {
    ls -t "$APP_DIR"/jujin-local/local-cli/target/jujin-local-cli-*.jar 2>/dev/null \
        | grep -v -e sources -e javadoc -e original | head -1 || true
}

deploy_jar() {
    mkdir -p "$DATA_DIR/bin"
    cp "$SRC_JAR" "$JAR"
    local cli
    cli="$(cli_src_jar)"
    if [ -n "$cli" ] && [ -f "$cli" ]; then
        cp "$cli" "$CLI_JAR"
        echo "TUI jar 已部署到 $CLI_JAR"
    else
        echo "WARN: 未找到 jujin-local-cli 产物，TUI 将使用开发态 target jar（若有）" >&2
    fi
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
        echo "构建 jujin-agent + TUI ..."
        # -am 保证 fresh clone / 本地仓库缺内部模块时也能从 reactor 构建依赖；
        # 与 bin/jujin.sh 的构建口径保持一致。
        (cd "$APP_DIR" && mvn -pl jujin-local/local-app,jujin-local/local-cli -am package -DskipTests -q)
        deploy_jar
    else
        echo "jar 已是最新，无需构建"
        # 老部署可能只有 app jar：补部署 CLI jar。
        [ -f "$CLI_JAR" ] || deploy_jar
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

setup_hint() {
    local port="$1"
    echo "Web UI: http://127.0.0.1:$port"
    echo "首次使用请打开 http://127.0.0.1:$port/setup（或 bin/tui.sh 后输入 /setup）"
    if [ "${OPEN_BROWSER:-0}" = "1" ] && [ -t 1 ]; then
        if command -v open >/dev/null 2>&1; then
            open "http://127.0.0.1:$port/setup" >/dev/null 2>&1 || true
        elif command -v xdg-open >/dev/null 2>&1; then
            xdg-open "http://127.0.0.1:$port/setup" >/dev/null 2>&1 || true
        else
            echo "WARN: OPEN_BROWSER=1 但未找到 open/xdg-open" >&2
        fi
    fi
}

cmd_start() {
    local port=$(default_port "$1")

    if running; then
        if health; then
            echo "jujin-agent 已在运行 (PID $(agent_pid))"
            setup_hint "$(agent_port)"
            return 0
        fi
        echo "ERROR: 进程在运行但 /healthz 不正常（PID $(agent_pid)）。先 stop，或查看日志。" >&2
        return 1
    fi
    [ -f "$JAR" ] || { echo "错误: $JAR 不存在，请先 jujin-agent.sh build"; exit 1; }

    rm -f "$DATA_DIR/store/fundamentals.lock.db"
    mkdir -p "$LOG_DIR" "$DATA_DIR/runtime"

    echo -n "启动 jujin-agent (端口 $port) ... "
    nohup java --enable-native-access=ALL-UNNAMED -Dfreeway.http.server.port="$port" -jar "$JAR" > "$STDOUT" 2>&1 &
    local pid=$!
    echo "$pid" > "$LAUNCHER_PID_FILE"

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
        if [ "$port" = "0" ]; then
            echo "失败：30s 内未检测到端口"
            kill "$pid" 2>/dev/null || true
            rm -f "$LAUNCHER_PID_FILE" "$PORT_FILE"
            return 1
        fi
    else
        echo "$port" > "$PORT_FILE"
    fi

    for i in $(seq 1 30); do
        sleep 1
        if health; then
            echo "完成 → http://localhost:$port"
            setup_hint "$port"
            return 0
        fi
    done
    echo "失败：30s 未就绪"
    kill "$pid" 2>/dev/null || true
    rm -f "$LAUNCHER_PID_FILE" "$PORT_FILE"
    return 1
}

cmd_stop() {
    if ! running; then
        echo "jujin-agent 未运行"
        rm -f "$LAUNCHER_PID_FILE" "$PORT_FILE"
        return 0
    fi
    local pid
    pid="$(agent_pid)"
    echo -n "停止 jujin-agent (PID $pid) ... "
    kill "$pid" 2>/dev/null || true
    for i in $(seq 1 15); do
        is_agent_pid "$pid" || { echo "完成"; rm -f "$LAUNCHER_PID_FILE" "$PORT_FILE"; return 0; }
        sleep 1
    done
    echo -n "强制终止 ... "
    kill -9 "$pid" 2>/dev/null || true
    rm -f "$LAUNCHER_PID_FILE" "$PORT_FILE"
    echo "完成"
}

cmd_restart() { cmd_stop; sleep 1; cmd_start "$1"; }

# ── 启停串行锁：同一 DATA_DIR 同时只允许一个 start/stop/restart ──
INSTANCE_LOCK_DIR="$DATA_DIR/runtime/agent.lock"
LOCK_HELD=0
release_instance_lock() {
    if [ "${LOCK_HELD:-0}" = "1" ]; then
        rm -rf "$INSTANCE_LOCK_DIR"
        LOCK_HELD=0
    fi
}
trap release_instance_lock EXIT
with_instance_lock() {
    mkdir -p "$DATA_DIR/runtime"
    local tries=0
    while ! mkdir "$INSTANCE_LOCK_DIR" 2>/dev/null; do
        local owner=""
        if [ -f "$INSTANCE_LOCK_DIR/pid" ]; then
            owner="$(tr -dc '0-9' < "$INSTANCE_LOCK_DIR/pid" 2>/dev/null || true)"
            if [ -n "$owner" ] && ! kill -0 "$owner" 2>/dev/null; then
                rm -rf "$INSTANCE_LOCK_DIR"
                continue
            fi
        fi
        tries=$((tries + 1))
        if [ "$tries" -ge 120 ]; then
            echo "ERROR: 另一个启停操作正在进行（lock $INSTANCE_LOCK_DIR）" >&2
            return 1
        fi
        sleep 1
    done
    echo "$$" > "$INSTANCE_LOCK_DIR/pid"
    LOCK_HELD=1
    "$@"
    local rc=$?
    release_instance_lock
    return $rc
}

cmd_status() {
    if running; then
        local pid
        pid="$(agent_pid)"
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
    start)   with_instance_lock cmd_start "$2" ;;
    stop)    with_instance_lock cmd_stop ;;
    restart) with_instance_lock cmd_restart "$2" ;;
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
