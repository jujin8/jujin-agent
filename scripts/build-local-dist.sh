#!/bin/bash
# 构建单机版绿色分发包：local_dist/
#
# 目录布局（可整体升级，升级只替换代码）：
#   bin/jujin-agent.jar      服务端 uber-jar（已内嵌前端）
#   bin/jujin-local-cli.jar  TUI 客户端 shaded jar
#   bin/jujin-agent.sh       启停/状态/日志/TUI
#   bin/tui.sh               TUI 启动器
#   bin/e2e-check.sh         一键闭环自检（启动/setup/对话/工具/回填）
#   bin/*.bat                Windows 启动器
#   data/                    公开数据根（行情/财报/因子/事件/快照），升级时保留
#   README.md / VERSION / config.example.json
#
# 用法：
#   scripts/build-local-dist.sh                      # 重新构建 + 生成 local_dist
#   scripts/build-local-dist.sh --skip-build         # 复用已有 target jar
#   scripts/build-local-dist.sh --with-runtime       # 额外 jlink 出 runtime/（需 JDK 25）
#   scripts/build-local-dist.sh --force              # 兼容参数：只覆盖代码文件（data/ 永不删除）
#
# 升级语义：先组装到临时目录，再替换 bin/、runtime/ 与元文件；
# $OUT/data 与私有根 ~/.jujin-agent 永不删除。
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
SKIP_BUILD=0
WITH_RUNTIME=0
FORCE=0
OUT=""
while [ $# -gt 0 ]; do
    case "$1" in
        --skip-build) SKIP_BUILD=1 ;;
        --with-runtime) WITH_RUNTIME=1 ;;
        --force) FORCE=1 ;;
        -h|--help) sed -n '2,21p' "$0" | sed 's/^# \{0,1\}//'; exit 0 ;;
        -*) echo "ERROR: 未知参数 $1" >&2; exit 2 ;;
        *) OUT="$1" ;;
    esac
    shift
done
OUT="${OUT:-$ROOT/local_dist}"
case "$OUT" in
    ""|"/"|"$HOME"|"$ROOT") echo "ERROR: 拒绝输出到 $OUT" >&2; exit 1 ;;
esac
# --force 只是兼容参数：覆盖代码文件是默认行为，data/ 在任何情况下都不会被删除。
if [ "$FORCE" = "1" ]; then
    echo "==> --force：只覆盖代码文件（bin/、runtime/、元文件），$OUT/data 保留"
fi

VERSION="$(cd "$ROOT" && mvn -q -DforceStdout help:evaluate -Dexpression=project.version 2>/dev/null | tail -1)"
case "$VERSION" in
    ""|*"BUILD FAILURE"*|*"ERROR"*)
        VERSION="$(awk '/<artifactId>jujin-agent<\/artifactId>/{getline; if ($0 ~ /<version>/) {gsub(/.*<version>|<\/version>.*/, ""); print; exit}}' "$ROOT/pom.xml")" ;;
esac
[ -n "$VERSION" ] || { echo "ERROR: 无法读取项目版本" >&2; exit 1; }
GIT_COMMIT="$(git -C "$ROOT" rev-parse --short HEAD 2>/dev/null || echo unknown)"
if [ -n "$(git -C "$ROOT" status --porcelain 2>/dev/null)" ]; then GIT_DIRTY=1; else GIT_DIRTY=0; fi
APP_JAR="$ROOT/jujin-local/local-app/target/jujin-agent.jar"
CLI_JAR="$ROOT/jujin-local/local-cli/target/jujin-local-cli-$VERSION.jar"

if [ "$SKIP_BUILD" = "0" ]; then
    echo "==> 构建 app + cli（前端会打包进 app jar）"
    # 必须带 -am：否则 shade 从 ~/.m2 取依赖，工作树里 market/abilities 的新代码
    # 不会被带进 shaded jar，发行包会静默落后于当前源码。
    (cd "$ROOT" && mvn -q -pl jujin-local/local-app,jujin-local/local-cli -am package -DskipTests)
fi
if [ "$GIT_DIRTY" = "1" ]; then
    echo "WARN: 工作树有未提交改动，产物标记 dirty=1（${GIT_COMMIT}）" >&2
fi

[ -f "$APP_JAR" ] || { echo "ERROR: 缺少 $APP_JAR" >&2; exit 1; }
[ -f "$CLI_JAR" ] || { echo "ERROR: 缺少 $CLI_JAR" >&2; exit 1; }
if ! jar tf "$APP_JAR" | grep -q '^frontend/index.html$'; then
    echo "ERROR: app jar 未内嵌前端（frontend/index.html 不存在）" >&2
    exit 1
fi
if ! jar tf "$CLI_JAR" | grep -q '^com/jujin/agent/cli/TuiMain.class$'; then
    echo "ERROR: CLI jar 缺少 TuiMain" >&2
    exit 1
fi

echo "==> 组装 ${OUT}（保留 ${OUT}/data）"
mkdir -p "$OUT"

# 旧布局（jar 与数据都在 lib/）升级：lib/data 是当年的公开数据根，先搬到 data/ 再替换代码。
# 任何情况下都不删除数据：只有“旧根有内容、新根为空”才移动；“两边都有内容”直接报错退出。
LEGACY_DATA="$OUT/lib/data"
if [ -d "$LEGACY_DATA" ]; then
    legacy_has_content=0
    data_has_content=0
    if [ -n "$(ls -A "$LEGACY_DATA" 2>/dev/null)" ]; then legacy_has_content=1; fi
    if [ -d "$OUT/data" ] && [ -n "$(ls -A "$OUT/data" 2>/dev/null)" ]; then data_has_content=1; fi
    if [ "$legacy_has_content" = "1" ] && [ "$data_has_content" = "1" ]; then
        echo "ERROR: $LEGACY_DATA 与 $OUT/data 都有内容，无法安全合并。" >&2
        echo "       请先人工确认哪份是有效数据（把另一份移到别处），本脚本不会删除任何数据。" >&2
        exit 1
    fi
    if [ "$legacy_has_content" = "1" ]; then
        echo "==> 迁移旧数据根 $LEGACY_DATA → $OUT/data"
        [ ! -d "$OUT/data" ] || rmdir "$OUT/data"
        mv "$LEGACY_DATA" "$OUT/data"
    else
        rmdir "$LEGACY_DATA"
    fi
fi

STAGE="$OUT/.stage.$$"
trap 'rm -rf "$STAGE"' EXIT
rm -rf "$STAGE"
mkdir -p "$STAGE/bin"
cp "$APP_JAR" "$STAGE/bin/jujin-agent.jar"
cp "$CLI_JAR" "$STAGE/bin/jujin-local-cli.jar"

if [ "$WITH_RUNTIME" = "1" ]; then
    echo "==> jlink 内置运行时（Java 25）"
    JAVA_HOME_FOR_JLINK="${JAVA_HOME:-$(dirname "$(dirname "$(command -v java)")")}"
    JLINK="$JAVA_HOME_FOR_JLINK/bin/jlink"
    [ -x "$JLINK" ] || { echo "ERROR: 找不到 jlink（需要 JDK 25，而不是 JRE）" >&2; exit 1; }
    "$JLINK" \
        --add-modules java.base,java.logging,java.net.http,java.desktop,java.sql,java.naming,java.management,java.security.jgss,java.xml,jdk.crypto.ec,jdk.crypto.cryptoki,jdk.unsupported,jdk.zipfs,jdk.httpserver,jdk.net,jdk.charsets,jdk.localedata \
        --strip-debug --no-header-files --no-man-pages --compress=zip-6 \
        --output "$STAGE/runtime"
fi

cat > "$STAGE/bin/jujin-agent.sh" <<'LAUNCHER'
#!/bin/bash
# jujin-agent 单机版启动器 —— 不依赖源码。
# 私有根（配置/账户/日志）：~/.jujin-agent（JJ_HOME 可覆盖）
# 公开数据根（行情/财报/因子/事件/快照）：安装目录/data（JJ_DATA 可覆盖）
set -e

DIST_DIR="$(cd "$(dirname "$0")/.." && pwd)"
JAR="$DIST_DIR/bin/jujin-agent.jar"
CLI_JAR="$DIST_DIR/bin/jujin-local-cli.jar"
DATA_DIR="${JJ_HOME:-$HOME/.jujin-agent}"
export JJ_HOME="$DATA_DIR"

# 「已初始化」= 有 marker 或任一公开库；空目录/空壳不算数据根。
data_initialized() {
    [ -d "$1" ] || return 1
    [ -f "$1/.jujin-data-root" ] && return 0
    local db
    for db in quote.db reference.db factor.db fundamental.db event.db snapshot.db; do
        [ -f "$1/$db" ] && return 0
    done
    return 1
}

# 公开数据根优先级（先看有没有数据，再看位置）：
#   a) 显式 JJ_DATA 且已初始化
#   b) JJ_DATA 空/不存在 → 安装目录/data（已初始化）
#   c) JJ_DATA 空/不存在 → ~/.jujin-agent/data（已初始化，旧发行包）
#   d) 两处都空 → 显式 JJ_DATA（首次初始化）；没设 → 安装目录/data
#
# 注意：这里用全局变量而不是 `DATA_ROOT="$(resolve_data_root)"` —— 命令替换是子 shell，
# 来源变量带不回来，后续就无法告诉用户"这次用的是哪个数据根、为什么"。
DATA_ROOT=""
DATA_ROOT_SOURCE=""
resolve_data_root() {
    if [ -n "${JJ_DATA:-}" ]; then
        if data_initialized "$JJ_DATA"; then
            DATA_ROOT="$JJ_DATA"; DATA_ROOT_SOURCE="JJ_DATA"; return 0
        fi
        if data_initialized "$DIST_DIR/data"; then
            DATA_ROOT="$DIST_DIR/data"; DATA_ROOT_SOURCE="install_env_empty"; return 0
        fi
        if data_initialized "$DATA_DIR/data"; then
            DATA_ROOT="$DATA_DIR/data"; DATA_ROOT_SOURCE="legacy_env_empty"; return 0
        fi
        DATA_ROOT="$JJ_DATA"; DATA_ROOT_SOURCE="JJ_DATA_FIRST"; return 0
    fi
    if data_initialized "$DIST_DIR/data"; then
        DATA_ROOT="$DIST_DIR/data"; DATA_ROOT_SOURCE="install"; return 0
    fi
    if data_initialized "$DATA_DIR/data"; then
        DATA_ROOT="$DATA_DIR/data"; DATA_ROOT_SOURCE="legacy"; return 0
    fi
    DATA_ROOT="$DIST_DIR/data"; DATA_ROOT_SOURCE="default"
}
resolve_data_root
# 显式 JJ_DATA 原样保留；只有兜底路径才由启动器补上安装目录/data。
export JJ_DATA="$DATA_ROOT"

# 把"用了哪个数据根、为什么"说清楚 —— 空 env/空 app 不能静默遮住真实数据。
data_hint() {
    case "$DATA_ROOT_SOURCE" in
        JJ_DATA)
            echo "数据根: ${DATA_ROOT}（显式 JJ_DATA，已初始化）"
            ;;
        install_env_empty)
            echo "数据根: ${DATA_ROOT}（JJ_DATA 未初始化，回退安装目录 data）"
            ;;
        legacy_env_empty)
            echo "数据根: ${DATA_ROOT}（JJ_DATA 未初始化，回退旧发行包数据根）"
            ;;
        JJ_DATA_FIRST)
            echo "数据根: ${DATA_ROOT}（来自 JJ_DATA；安装目录 data 为空，按 JJ_DATA 使用）"
            ;;
        install)
            echo "数据根: ${DATA_ROOT}（安装目录 data）"
            ;;
        legacy)
            echo "数据根: ${DATA_ROOT}（旧发行包数据根；可用 JJ_DATA 指定新根）"
            ;;
        *)
            echo "数据根: ${DATA_ROOT}（安装目录 data，首次启动将初始化）"
            ;;
    esac
}
LAUNCHER_PID_FILE="$DATA_DIR/runtime/agent.launcher.pid"
PORT_FILE="$DATA_DIR/runtime/agent.port"
LOG_DIR="$DATA_DIR/logs"
STDOUT="$LOG_DIR/jujin-agent.log"

if [ -z "${JAVA_BIN:-}" ]; then
    if [ -x "$DIST_DIR/runtime/bin/java" ]; then
        JAVA_BIN="$DIST_DIR/runtime/bin/java"
    else
        JAVA_BIN="java"
    fi
fi
JAVA_NATIVE=(--enable-native-access=ALL-UNNAMED)

usage() {
    cat <<EOF
用法: $(basename "$0") {start [port] | stop | restart [port] | status | log | tui [port] | help}

  start [port]   启动（默认读取 config.json，未配置则 8080；0 = 随机端口）
  stop           停止
  restart [port] 重启
  status         运行状态
  log            实时日志
  tui [port]     连接本机 agent 进终端界面

$(data_hint)
配置根: ${DATA_DIR}（可用 JJ_HOME 覆盖）
升级时只替换 bin/（及可选 runtime/），不要删除 data/ 或 ${DATA_DIR}。
EOF
}

java_version() {
    "$JAVA_BIN" -version 2>&1 | awk -F'"' '/version/ {print $2; exit}'
}

require_java() {
    local v major
    v="$(java_version)"
    major="${v%%.*}"
    if [ -z "$major" ] || ! [ "$major" -ge 25 ] 2>/dev/null; then
        echo "ERROR: 需要 Java 25，当前: ${v:-未知}（${JAVA_BIN}）" >&2
        echo "       macOS: brew install openjdk@25；Linux: 安装 JDK 25；或设置 JAVA_BIN 指向 JDK 25。" >&2
        exit 1
    fi
}

# pid 文件里的数字（文件不存在或内容非法时为空）。
pid_file_pid() {
    [ -f "$LAUNCHER_PID_FILE" ] || return 1
    cut -d: -f1 "$LAUNCHER_PID_FILE" 2>/dev/null | tr -dc '0-9' | head -c 20
}

# 只认命令行里带本发行包**精确 jar 路径**的存活进程，防 PID 复用/误杀其它安装。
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
# 手工 `java -jar .../jujin-agent.jar` 启动、没有 pid 文件时也能认出来。
find_agent_pid() {
    local pid port
    pid="$(pid_file_pid || true)"
    if [ -n "$pid" ]; then
        if is_agent_pid "$pid"; then
            echo "$pid"
            return 0
        fi
        rm -f "$LAUNCHER_PID_FILE"   # 过期/非法 pid 文件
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
    # 只扫描精确 `-jar $JAR` 的进程，不再采用通用 jujin-agent.jar 兜底。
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
    # 端口文件缺失（手工 java -jar / 旧文件被清理）时，从实际 PID 反查监听端口。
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

# 未显式传端口时：PORT 环境变量 > config.json 的 freeway.http.server.port > 8080。
default_port() {
    if [ -n "${1:-}" ]; then echo "$1"; return; fi
    if [ -n "${PORT:-}" ]; then echo "$PORT"; return; fi
    local p=""
    if [ -f "$DATA_DIR/config.json" ]; then
        p="$(sed -n 's/.*"port"[[:space:]]*:[[:space:]]*\([0-9][0-9]*\).*/\1/p' "$DATA_DIR/config.json" 2>/dev/null | head -1 || true)"
    fi
    echo "${p:-8080}"
}

health() {
    curl -sf -m 2 "http://127.0.0.1:$(agent_port)/healthz" >/dev/null 2>&1
}

setup_hint() {
    local port="$1"
    echo "Web UI: http://127.0.0.1:$port"
    echo "首次使用请打开 http://127.0.0.1:$port/setup（或 $DIST_DIR/bin/tui.sh 后输入 /setup）"
    data_hint
    if [ "${OPEN_BROWSER:-0}" = "1" ] && [ -t 1 ]; then
        if command -v open >/dev/null 2>&1; then
            open "http://127.0.0.1:$port/setup" >/dev/null 2>&1 || true
        elif command -v xdg-open >/dev/null 2>&1; then
            xdg-open "http://127.0.0.1:$port/setup" >/dev/null 2>&1 || true
        fi
    fi
}

cmd_start() {
    local explicit="${1:-}"
    local port
    port="$(default_port "$explicit")"
    require_java
    [ -f "$JAR" ] || { echo "ERROR: 缺少 $JAR" >&2; exit 1; }
    if running; then
        if health; then
            echo "jujin-agent 已在运行 (PID $(agent_pid))"
            setup_hint "$(agent_port)"
            return 0
        fi
        echo "ERROR: 进程在运行但 /healthz 不正常（PID $(agent_pid)）。先 stop，或查看日志。" >&2
        return 1
    fi
    mkdir -p "$DATA_DIR/runtime" "$LOG_DIR" "$DATA_ROOT"

    local -a cmd=("$JAVA_BIN" "${JAVA_NATIVE[@]}")
    # 只有显式端口/PORT 才用 -D 覆盖；否则把端口交给 AgentApp 的 config.json 解析。
    if [ -n "$explicit" ] || [ -n "${PORT:-}" ]; then
        cmd+=("-Dfreeway.http.server.port=$port")
    fi
    # JAVA_OPTS 允许用户传 -Xmx 等；故意不引号，按空格拆成多个参数。
    cmd+=(${JAVA_OPTS:-})
    cmd+=(-jar "$JAR")

    echo -n "启动 jujin-agent (端口 $port) ... "
    nohup "${cmd[@]}" > "$STDOUT" 2>&1 &
    local pid=$!
    echo "$pid" > "$LAUNCHER_PID_FILE"

    if [ "$port" = "0" ]; then
        local found=""
        for _ in $(seq 1 60); do
            sleep 1
            found="$(grep -o "started on 127\.0\.0\.1:[0-9]*" "$STDOUT" 2>/dev/null | tail -1 | grep -o '[0-9]*$' || true)"
            if [ -n "$found" ]; then
                port="$found"
                echo "$port" > "$PORT_FILE"
                break
            fi
        done
        if [ -z "$found" ]; then
            echo "失败：60s 内未检测到端口"
            kill "$pid" 2>/dev/null || true
            rm -f "$LAUNCHER_PID_FILE" "$PORT_FILE"
            tail -20 "$STDOUT" >&2 || true
            return 1
        fi
    else
        echo "$port" > "$PORT_FILE"
    fi

    for _ in $(seq 1 60); do
        sleep 1
        if health; then
            echo "完成"
            setup_hint "$port"
            return 0
        fi
    done
    echo "失败：60s 未就绪"
    kill "$pid" 2>/dev/null || true
    rm -f "$LAUNCHER_PID_FILE" "$PORT_FILE"
    tail -30 "$STDOUT" >&2 || true
    return 1
}

cmd_restart() { cmd_stop; sleep 1; cmd_start "$1"; }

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
    for _ in $(seq 1 15); do
        is_agent_pid "$pid" || { echo "完成"; rm -f "$LAUNCHER_PID_FILE" "$PORT_FILE"; return 0; }
        sleep 1
    done
    kill -9 "$pid" 2>/dev/null || true
    rm -f "$LAUNCHER_PID_FILE" "$PORT_FILE"
    echo "完成"
}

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
        echo "jujin-agent 运行中 | PID $(agent_pid) | 端口 $(agent_port)"
        health && echo "健康: ok" || echo "健康: 异常"
        echo "Setup: http://127.0.0.1:$(agent_port)/setup"
        data_hint
    else
        echo "jujin-agent 已停止"
    fi
}

cmd_tui() {
    local port="${1:-$(agent_port)}"
    require_java
    [ -f "$CLI_JAR" ] || { echo "ERROR: 缺少 $CLI_JAR" >&2; exit 1; }
    exec "$JAVA_BIN" "${JAVA_NATIVE[@]}" ${JAVA_OPTS:-} -cp "$CLI_JAR" \
        com.jujin.agent.cli.TuiMain --base "http://127.0.0.1:$port" --account local
}

case "${1:-help}" in
    start)   shift; with_instance_lock cmd_start "${1:-}" ;;
    stop)    with_instance_lock cmd_stop ;;
    restart) shift; with_instance_lock cmd_restart "${1:-}" ;;
    status)  cmd_status ;;
    log)     [ -f "$STDOUT" ] || { echo "还没有日志: $STDOUT" >&2; exit 1; }; tail -f "$STDOUT" ;;
    tui)     shift; cmd_tui "${1:-}" ;;
    help|-h|--help) usage ;;
    *) usage; exit 2 ;;
esac

LAUNCHER

cat > "$STAGE/bin/tui.sh" <<'LAUNCHER'
#!/bin/bash
# jujin-agent 单机版 TUI 启动器。
set -e
DIST_DIR="$(cd "$(dirname "$0")/.." && pwd)"
CLI_JAR="$DIST_DIR/bin/jujin-local-cli.jar"
DATA_DIR="${JJ_HOME:-$HOME/.jujin-agent}"
PORT_FILE="$DATA_DIR/runtime/agent.port"
if [ -z "${JAVA_BIN:-}" ]; then
    if [ -x "$DIST_DIR/runtime/bin/java" ]; then
        JAVA_BIN="$DIST_DIR/runtime/bin/java"
    else
        JAVA_BIN="java"
    fi
fi
JAVA_NATIVE=(--enable-native-access=ALL-UNNAMED)

java_version() { "$JAVA_BIN" -version 2>&1 | awk -F'"' '/version/ {print $2; exit}'; }
require_java() {
    local v major
    v="$(java_version)"; major="${v%%.*}"
    if [ -z "$major" ] || ! [ "$major" -ge 25 ] 2>/dev/null; then
        echo "ERROR: 需要 Java 25，当前: ${v:-未知}（${JAVA_BIN}）" >&2
        echo "       macOS: brew install openjdk@25；Linux: 安装 JDK 25；或设置 JAVA_BIN 指向 JDK 25。" >&2
        exit 1
    fi
}

PORT=""; BASE=""; AUTO_START=1
ACCOUNT="${TUI_ACCOUNT:-local}"; SESSION="${TUI_SESSION:-main}"
while [ $# -gt 0 ]; do
    case "$1" in
        --no-start) AUTO_START=0; shift ;;
        --base) [ $# -ge 2 ] || { echo "缺少 --base 的值" >&2; exit 2; }; BASE="$2"; shift 2 ;;
        --account) [ $# -ge 2 ] || { echo "缺少 --account 的值" >&2; exit 2; }; ACCOUNT="$2"; shift 2 ;;
        --session) [ $# -ge 2 ] || { echo "缺少 --session 的值" >&2; exit 2; }; SESSION="$2"; shift 2 ;;
        -h|--help)
            echo "用法: $(basename "$0") [--base http://127.0.0.1:8080] [--account local] [--session main] [--no-start] [port]"
            exit 0 ;;
        [0-9]*) PORT="$1"; shift ;;
        *) echo "未知参数: $1" >&2; exit 2 ;;
    esac
done
[ -f "$CLI_JAR" ] || { echo "ERROR: 缺少 $CLI_JAR" >&2; exit 1; }
require_java

if [ -n "$BASE" ]; then
    exec "$JAVA_BIN" "${JAVA_NATIVE[@]}" ${JAVA_OPTS:-} -cp "$CLI_JAR" com.jujin.agent.cli.TuiMain \
        --base "$BASE" --account "$ACCOUNT" --session "$SESSION"
fi
if [ -n "${TUI_API_URL:-}" ]; then
    exec "$JAVA_BIN" "${JAVA_NATIVE[@]}" ${JAVA_OPTS:-} -cp "$CLI_JAR" com.jujin.agent.cli.TuiMain \
        --account "$ACCOUNT" --session "$SESSION"
fi

if [ -z "$PORT" ] && [ -f "$PORT_FILE" ]; then PORT="$(cat "$PORT_FILE")"; fi
PORT="${PORT:-8080}"
healthy() { curl -sf -o /dev/null --max-time 2 "http://127.0.0.1:$PORT/healthz"; }
if ! healthy; then
    if [ "$AUTO_START" = "0" ]; then
        echo "agent 未在 $PORT 运行；先执行 $DIST_DIR/bin/jujin-agent.sh start $PORT" >&2
        exit 1
    fi
    "$DIST_DIR/bin/jujin-agent.sh" start "$PORT"
    if [ -f "$PORT_FILE" ]; then PORT="$(cat "$PORT_FILE")"; fi
fi
exec "$JAVA_BIN" "${JAVA_NATIVE[@]}" ${JAVA_OPTS:-} -cp "$CLI_JAR" com.jujin.agent.cli.TuiMain \
    --base "http://127.0.0.1:$PORT" --account "$ACCOUNT" --session "$SESSION"

LAUNCHER

cat > "$STAGE/bin/jujin-agent.bat" <<'LAUNCHER'
@echo off
chcp.com 65001 >nul
setlocal enabledelayedexpansion
set DIST_DIR=%~dp0..
set JAR=%DIST_DIR%\bin\jujin-agent.jar
set CLI_JAR=%DIST_DIR%\bin\jujin-local-cli.jar
set DATA_DIR=%USERPROFILE%\.jujin-agent
set JJ_HOME=%DATA_DIR%
rem 公开数据根：显式 JJ_DATA > 安装目录\data（已初始化）> 旧包 %DATA_DIR%\data（已初始化）> 安装目录\data
if defined JJ_DATA goto :jj_data_ready
set "JJ_DATA=%DIST_DIR%\data"
call :jj_data_initialized "%DIST_DIR%\data"
if not errorlevel 1 goto :jj_data_ready
call :jj_data_initialized "%DATA_DIR%\data"
if not errorlevel 1 set "JJ_DATA=%DATA_DIR%\data"
:jj_data_ready
set LAUNCHER_PID_FILE=%DATA_DIR%\runtime\agent.launcher.pid
set PORT_FILE=%DATA_DIR%\runtime\agent.port
set LOG_DIR=%DATA_DIR%\logs
set STDOUT=%LOG_DIR%\jujin-agent.log
set JAVA_OPTS=--enable-native-access=ALL-UNNAMED %JAVA_OPTS%

if /i "%1"=="start" goto start
if /i "%1"=="stop" goto stop
if /i "%1"=="status" goto status
if /i "%1"=="log" goto log
if /i "%1"=="tui" goto tui
goto usage

:start
set PORT=%2
if "%PORT%"=="" set PORT=8080
if "%PORT%"=="0" (echo 错误: Windows 启动器暂不支持随机端口 & exit /b 1)
if not exist "%JAR%" (echo 错误: 缺少 %JAR% & exit /b 1)
if not exist "%LOG_DIR%" md "%LOG_DIR%"
if not exist "%DATA_DIR%\runtime" md "%DATA_DIR%\runtime"
if not exist "%JJ_DATA%" md "%JJ_DATA%"
echo %PORT%> "%PORT_FILE%"
echo 启动 jujin-agent ^(端口 %PORT%^) ...
start "" /b java %JAVA_OPTS% -Dfreeway.http.server.port=%PORT% -jar "%JAR%" > "%STDOUT%" 2>&1
for /f "tokens=1" %%p in ('jps -l ^| findstr /C:"%JAR%"') do if not defined APPPID set APPPID=%%p
if defined APPPID echo !APPPID!> "%LAUNCHER_PID_FILE%"
for /L %%i in (1,1,60) do (
    timeout /t 1 /nobreak >nul
    curl -sf -m 2 "http://127.0.0.1:%PORT%/healthz" >nul 2>&1
    if not errorlevel 1 (
        echo 完成
        echo Web UI: http://127.0.0.1:%PORT%
        echo 首次使用请打开 http://127.0.0.1:%PORT%/setup
        exit /b 0
    )
)
echo 失败: 60s 未就绪，查看 %STDOUT%
exit /b 1

:stop
for /f "tokens=1" %%p in ('jps -l ^| findstr /C:"%JAR%"') do taskkill /PID %%p /F >nul 2>&1
del "%LAUNCHER_PID_FILE%" "%PORT_FILE%" 2>nul
echo 已停止
exit /b 0

:status
if exist "%PORT_FILE%" (set /p PORT=<"%PORT_FILE%") else (set PORT=8080)
curl -sf -m 2 "http://127.0.0.1:!PORT!/healthz" >nul 2>&1
if errorlevel 1 (echo 已停止) else (echo 运行中 ^| 端口 !PORT! ^| http://127.0.0.1:!PORT!/setup)
exit /b 0

:log
if not exist "%STDOUT%" (echo 还没有日志 & exit /b 1)
powershell -NoProfile -Command "Get-Content -Wait '%STDOUT%'"
exit /b 0

:tui
set PORT=%2
if "%PORT%"=="" (
  if exist "%PORT_FILE%" (set /p PORT=<"%PORT_FILE%") else (set PORT=8080)
)
java %JAVA_OPTS% -cp "%CLI_JAR%" com.jujin.agent.cli.TuiMain --base "http://127.0.0.1:%PORT%" --account local
exit /b %errorlevel%

:jj_data_initialized
if exist "%~1\.jujin-data-root" exit /b 0
for %%d in (quote.db reference.db factor.db fundamental.db event.db snapshot.db) do if exist "%~1\%%d" exit /b 0
exit /b 1

:usage
echo 用法: %~nx0 {start [port] ^| stop ^| status ^| log ^| tui [port]}
exit /b 2
LAUNCHER

cat > "$STAGE/bin/tui.bat" <<'LAUNCHER'
@echo off
chcp.com 65001 >nul
setlocal enabledelayedexpansion
set DIST_DIR=%~dp0..
set CLI_JAR=%DIST_DIR%\bin\jujin-local-cli.jar
set DATA_DIR=%USERPROFILE%\.jujin-agent
set PORT_FILE=%DATA_DIR%\runtime\agent.port
if not exist "%CLI_JAR%" (echo 错误: 缺少 %CLI_JAR% & exit /b 1)
if exist "%PORT_FILE%" (set /p PORT=<"%PORT_FILE%") else (set PORT=8080)
java --enable-native-access=ALL-UNNAMED -cp "%CLI_JAR%" com.jujin.agent.cli.TuiMain --base "http://127.0.0.1:!PORT!" --account local
exit /b %errorlevel%
LAUNCHER

cp "$ROOT/scripts/e2e-check-dist.sh" "$STAGE/bin/e2e-check.sh"
chmod +x "$STAGE/bin/jujin-agent.sh" "$STAGE/bin/tui.sh" "$STAGE/bin/e2e-check.sh"

cat > "$STAGE/config.example.json" <<'JSON'
{
  "freeway": {
    "http": {
      "server": {
        "port": 8080
      }
    }
  },
  "data": {
    "backfill": {
      "auto": "auto",
      "floor-date": "2018-01-01"
    }
  }
}
JSON

cat > "$STAGE/VERSION" <<EOF
version=$VERSION
git_commit=$GIT_COMMIT
git_dirty=$GIT_DIRTY
with_runtime=$WITH_RUNTIME
built_at=$(date -u '+%Y-%m-%dT%H:%M:%SZ')
app_jar=bin/jujin-agent.jar
tui_jar=bin/jujin-local-cli.jar
EOF

cat > "$STAGE/README.md" <<'README'
# jujin-agent 单机版

绿色分发包：Java 服务端 + Web UI + TUI 客户端，不需要源码或 Maven。

```
local_dist/
├── bin/    # jujin-agent.jar、jujin-local-cli.jar、启停/TUI 脚本
└── data/   # 公开数据根（行情/财报/因子/事件/快照）
```

私有数据（config/accounts/logs/outputs/runtime）固定放 `~/.jujin-agent`。
整个 `local_dist` 可原地升级：只替换 `bin/`（及可选 `runtime/`），`data/` 和
`~/.jujin-agent` 不会被删除。

## 运行要求

- Java **25**（`java -version` 检查）
- macOS / Linux 用 `bin/*.sh`；Windows `bin/*.bat` 目前为实验性启动器（不支持随机端口/配置端口，推荐 WSL）
- 启动脚本用 `curl` 探活（macOS/Linux 一般自带）
- 可选：构建时加 `--with-runtime`，会打包一个只含所需模块的 Java 25 运行时到 `runtime/`

## 快速开始

```bash
cd local_dist
./bin/jujin-agent.sh start
```

打开 `http://127.0.0.1:8080/setup`，填写模型网关/模型/API Key，点“测试连接”，
通过后“保存并开始使用”。账户级配置保存后立即生效，不需要重启。

终端用户也可以：

```bash
./bin/tui.sh            # 服务没跑会自动 start；进入后输入 /setup
```

打包后一键自检完整闭环（启动 → setup 测连/保存 → 对话 → 工具调用 → 后台回填）：

```bash
./bin/e2e-check.sh
# 或使用已有行情库验证回填：
./bin/e2e-check.sh --data ./data
# 保留临时目录和日志，便于排查失败：
./bin/e2e-check.sh --keep
```

脚本默认使用临时 `JJ_HOME`、临时种子数据根（20 只股票）和本地 fake OpenAI 网关，
不碰真实账户、行情库或模型额度；退出码 0 表示通过。

### 每一步检查什么

| 步骤 | 预期输出 | 检查内容 |
|---|---|---|
| 数据根 | `✓ 数据根: ...` | 默认临时种子根；`--data` 时使用指定根，且必须有 `market/stocks.jsonl` |
| fake 网关 | `✓ stub 网关: http://127.0.0.1:<port>/v1` | 本地 `/models` 可用，不消耗真实模型 |
| 启动 | `✓ 启动: http://127.0.0.1:<port>` | 解压目录里的 `jujin-agent.sh start 0` 成功，写入 `runtime/agent.port` |
| 健康/页面 | `✓ /healthz 200 /setup 200（SPA）` | 服务端和嵌入前端都能打开 |
| 连接测试 | `✓ /api/setup/llm/test 双模型通过` | fast/deep 各完成一次最小 chat |
| 保存/状态 | `✓ setup 已配置、已验证、备用网关已清空` | `configured/keySource=account/verified={fast,deep}/nextStep=READY/backupConfigured=false` |
| 对话/工具 | `✓ 对话完成，data_status 工具已执行` | `/api/chat` 返回文本，fake 网关日志出现 `TOOL data_status` |
| 后台回填 | `✓ 后台回填 running: percent=... floor=... window=...` | 自动回填（或显式启动）进入 running，窗口按近→远 |
| 暂停 | `✓ 回填已暂停` | `DELETE /api/data/backfill` 后 `running=false` |
| 总结果 | `✅ local_dist 闭环 E2E 通过` | 全部步骤通过；默认清理临时目录 |

> 默认种子只用于验证链路。后台回填会真实请求行情源；脚本在确认 running 后会暂停，
> 不等待全市场补完。想验证已有数据/真实回填进度，用 `--data <已初始化数据根>`；
> 这会在这份数据根上真实启动并暂停回填，执行前请确认可以接受。

### 失败排查

**脚本启动前失败**

- `需要 java/curl/python3`：安装对应命令；Java 必须是 **25**。
- 旧版发行包的数据在 `lib/data`：构建脚本升级时会自动搬到 `data/`；若 `data/` 也已有内容，
  构建会报错并保留两份，需人工确认后再合并，不会删除任何数据。
- `--data` 指定目录缺 `market/stocks.jsonl`：不是已初始化的公开数据根。

**启动失败**

- 看 `--keep` 保留目录里的 `app-start.log`、`$JJ_HOME/logs/jujin-agent.log`。
- 端口由脚本随机选择，一般不是端口冲突；优先看 Java 版本、数据根权限、
  `runtime/agent.port` 是否生成。
- `启动失败` 且日志有 `NoSuchFileException`：确认使用的是当前发行包（含
  LayoutMigration 跳过运行中 jar 的修复）。

**setup 测试失败**

- `ok=false`：看 checks 里的 HTTP 状态/错误；fake 网关应返回 `/models` 200 和最小 chat 200。
- `需要合法的 JSON 请求体`（400）是预期行为，不是服务端 500。
- 保存后 `verified` 不是 true：确认 `PUT` 使用 `scope=account`，且 key/base/models 与测试一致；
  向导保存会清空 `LLM_BACKUP_URL`，所以 `backupConfigured` 应为 false。

**对话/工具失败**

- 503：setup 没有真正保存成功，或当前账户/全局 key 为空。
- 回复没有“工具调用已执行”：看 `--keep` 的 `llm.log` 是否有 `TOOL data_status`；
  没有说明模型没有发出工具调用，检查 fake 网关和请求里的 tools。
- 回复里工具结果为空：种子数据根本来没有行情，属于正常；用 `--data` 可看到已有覆盖。

**后台回填没有 running**

- 先看 `GET /api/setup/status` 的 `stockIndexCodes`，以及 `GET /api/data/backfill/progress` 的 `status`。
- `stockIndexCodes=0`：数据根没有股票索引；用 `--data` 指向含 `market/stocks.jsonl` 的根。
- `400 股票列表尚未加载`：同上；这不是回填按钮坏了，是索引未就绪。
- 网络失败可能让窗口很快 paused；脚本会尝试显式启动一次。仍失败就看 app 日志和
  数据源连通性。默认种子会真实请求行情源，离线环境不保证补全，只验证后台任务启动。

**清理**

默认退出会停止服务、暂停回填并删除临时目录。失败时加 `--keep` 保留：

```text
<tmp>/app-start.log
<tmp>/llm.log
<tmp>/home/logs/jujin-agent.log
<tmp>/home/runtime/backfill/progress.json
```

## 常用命令

```bash
./bin/jujin-agent.sh start [port]   # 启动，默认读 config.json（未配置 8080）；0 = 随机端口
./bin/jujin-agent.sh stop
./bin/jujin-agent.sh restart [port]
./bin/jujin-agent.sh status
./bin/jujin-agent.sh log
./bin/jujin-agent.sh tui [port]
./bin/tui.sh --base http://127.0.0.1:8080 --account local
```

## 数据和配置

默认配置根：`~/.jujin-agent`；默认公开数据根：安装目录下的 `data/`。

启动器决定公开数据根的优先级（升级后旧数据不会突然看不见）：

1. 显式 `JJ_DATA`
2. `<安装目录>/data`（已初始化）
3. `~/.jujin-agent/data`（已初始化，旧版发行包的数据根）
4. `<安装目录>/data`（新安装，首次启动初始化）

「已初始化」指有 `.jujin-data-root` 或任一公开库文件；空目录不算。

**首次启动时安装目录 `data/` 为空，仍可用测试数据根**（空目录不会挡住 `JJ_DATA`）：

```bash
JJ_DATA=/path/to/test-data ./bin/jujin-agent.sh start
```

启动输出会显示这次数据根的来源：`来自 JJ_DATA` / `安装目录 data` / `旧发行包数据根`；
`status` 和 `help` 里也会带上同样的说明。

- `config.json`：可选机器配置（端口、全局 key、回填参数等）
- `accounts/`：账户私有数据（自选/画像/会话/记忆/账本）
- `store/`：诊断历史、记忆等本地库（不可丢）
- `outputs/`：回测/报告等产出（可重建）
- `runtime/`、`logs/`：PID/端口/日志
- `<安装目录>/data/`：quote / reference / factor 三个公开库（`JJ_DATA` 可单独覆盖）

旧版本可能遗留 `market/`、`cache/`、`diagnosis/`、`bin/` 等私有根目录；新安装不再创建，
也不会自动删除。

用 `JJ_HOME=/path` 可以整体迁移私有数据；只用 `JJ_DATA=/path` 可以单独迁移公开数据。
升级时只替换 `bin/`（以及可选 `runtime/`），**不要删除 `data/` 和 `~/.jujin-agent`**。

## 可选配置

复制 `config.example.json` 到 `~/.jujin-agent/config.json` 后按需修改；
也可以只用环境变量/`/setup`。示例：

```json
{
  "freeway": { "http": { "server": { "port": 8080 } } },
  "data": { "backfill": { "auto": "auto", "floor-date": "2018-01-01" } }
}
```

## 说明

- 默认只监听 `127.0.0.1`，不要直接把本机 0 门禁服务暴露到局域网。
- 首次启动后会自动在后台按窗口回填行情；回填不阻塞对话。
- 前端已内嵌在 `bin/jujin-agent.jar`，无需单独部署静态文件。
- Windows 启动器为实验性：不支持随机端口和从 `config.json` 读端口；生产/长期运行建议 WSL。
- 代码与数据分离：`bin/` 中不会生成 `data/`，替换 `bin/` 不会删库。
README

# ── 替换代码（保留 data/）────────────────────────────────
if [ -d "$OUT/lib/data" ]; then
    echo "ERROR: $OUT/lib/data 仍然存在，拒绝删除旧 lib/（数据必须先迁移）" >&2
    exit 1
fi
rm -rf "$OUT/bin"
mv "$STAGE/bin" "$OUT/bin"
if [ -d "$STAGE/runtime" ]; then
    rm -rf "$OUT/runtime"
    mv "$STAGE/runtime" "$OUT/runtime"
elif [ -d "$OUT/runtime" ]; then
    echo "==> 保留已有 $OUT/runtime（本次未加 --with-runtime）"
fi
cp "$STAGE/README.md" "$OUT/README.md"
cp "$STAGE/VERSION" "$OUT/VERSION"
cp "$STAGE/config.example.json" "$OUT/config.example.json"
# 旧 lib/ 此时只剩代码文件（数据已搬到 data/）；删掉不影响任何数据。
if [ -d "$OUT/lib" ]; then
    rm -rf "$OUT/lib"
fi
mkdir -p "$OUT/data"
rm -rf "$STAGE"

echo "==> 完成：${OUT}（data/ 未统计，公开库可能很大）"
du -sh "$OUT/bin"/* | sort -h
