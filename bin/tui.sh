#!/bin/bash
# tui.sh — 一键进终端界面（自动确认服务在跑）
#
#   ./bin/tui.sh                  # 用当前 agent 端口（没有就按 8080，并自动启动）
#   ./bin/tui.sh 9090             # 指定端口
#   ./bin/tui.sh --base http://127.0.0.1:9090  # 指定服务地址（可远端）
#   ./bin/tui.sh --session main   # 指定初始会话
#   ./bin/tui.sh --account local  # 指定本地账户
#   ./bin/tui.sh --no-start       # 只连接，不替你启动服务
#
# 说明：
#   - 这是**客户端**脚本，不是服务启停脚本（服务用 bin/jujin-agent.sh start/stop）
#   - 服务没跑时默认帮你起（首次体验友好）；--no-start 则只报错退出
#   - 设置 TUI_API_URL 时直接连接该地址，不探测本机端口也不自动启动
set -e

APP_DIR="$(cd "$(dirname "$0")/.." && pwd)"
DATA_DIR="${JJ_HOME:-$HOME/.jujin-agent}"
JAR_DEPLOYED="$DATA_DIR/bin/jujin-agent-cli.jar"
# target 产物：直接 glob，不调 mvn（启动脚本不该因为 mvn 慢/离线而卡住）
# 必须是 **CLI shaded jar**：app jar 里没有 TuiMain（app 刻意不依赖 cli）。
JAR_TARGET="$(ls -t "$APP_DIR"/jujin-local/local-cli/target/jujin-agent-cli-*.jar 2>/dev/null \
    | grep -v -e sources -e javadoc -e original | head -1 || true)"
PORT_FILE="$DATA_DIR/runtime/agent.port"
PID_FILE="$DATA_DIR/runtime/agent.pid"

PORT=""
BASE=""
AUTO_START=1
ACCOUNT="${TUI_ACCOUNT:-${JUJIN_ACCOUNT:-local}}"
SESSION="${TUI_SESSION:-main}"
while [ $# -gt 0 ]; do
    case "$1" in
        --no-start) AUTO_START=0; shift ;;
        --base)
            [ $# -ge 2 ] || { echo "缺少 --base 的值" >&2; exit 2; }
            BASE="$2"; shift 2 ;;
        --account)
            [ $# -ge 2 ] || { echo "缺少 --account 的值" >&2; exit 2; }
            ACCOUNT="$2"; shift 2 ;;
        --session)
            [ $# -ge 2 ] || { echo "缺少 --session 的值" >&2; exit 2; }
            SESSION="$2"; shift 2 ;;
        -h|--help)  sed -n '2,14p' "$0" | sed 's/^# \{0,1\}//'; exit 0 ;;
        [0-9]*)     PORT="$1"; shift ;;
        *)          echo "未知参数: ${1}（用法见 --help）" >&2; exit 2 ;;
    esac
done

# 端口优先级：**运行中的 agent** > 命令行 > 8080
#
# 为什么要先看运行中的：`jujin-agent.sh` 是单实例（一个 PID 文件）。
# 用户传了一个新端口而旧实例在跑时，`start` 会被拒 —— 实测表现为"启动超时"，
# 而真正的原因是"你想起的那个实例已经在别的端口上跑着"。
RUNNING_PORT=""
if [ -f "$PID_FILE" ] && kill -0 "$(cut -d: -f1 "$PID_FILE" 2>/dev/null)" 2>/dev/null; then
    RUNNING_PORT="$(cat "$PORT_FILE" 2>/dev/null || true)"
fi
if [ -n "$RUNNING_PORT" ]; then
    if [ -n "$PORT" ] && [ "$PORT" != "$RUNNING_PORT" ]; then
        printf '注意: 已有 agent 在 %s 端口运行；本次按它连接（单实例，不再另起 %s）\n' \
            "$RUNNING_PORT" "$PORT" >&2
    fi
    PORT="$RUNNING_PORT"
fi
if [ -z "$PORT" ] && [ -f "$PORT_FILE" ]; then PORT="$(cat "$PORT_FILE")"; fi
PORT="${PORT:-8080}"

# jar 选择：优先用部署的那份（与正在跑的 agent 同版本）
JAR="$JAR_DEPLOYED"
if [ ! -f "$JAR" ]; then
    if [ -n "$JAR_TARGET" ] && [ -f "$JAR_TARGET" ]; then
        JAR="$JAR_TARGET"
        echo "提示: 未找到部署的 TUI jar，使用 target 构建产物"
    else
        echo "未找到 TUI jar —— 先执行: bin/jujin-agent.sh build" >&2
        exit 1
    fi
fi

if [ -n "$BASE" ]; then
    # 显式远端/自定义地址：不探测本机端口，也不替用户启动本机服务。
    exec java -cp "$JAR" com.jujin.agent.cli.TuiMain \
        --base "$BASE" --account "$ACCOUNT" --session "$SESSION"
fi

if [ -n "${TUI_API_URL:-}" ]; then
    exec java -cp "$JAR" com.jujin.agent.cli.TuiMain \
        --account "$ACCOUNT" --session "$SESSION"
fi

healthy() { curl -sf -o /dev/null --max-time 2 "http://127.0.0.1:$PORT/healthz"; }

if ! healthy; then
    if [ "$AUTO_START" -eq 0 ]; then
        echo "agent 未在 $PORT 端口运行 —— 先执行: bin/jujin-agent.sh start $PORT" >&2
        exit 1
    fi
    printf 'agent 未运行，正在启动（端口 %s）…\n' "$PORT"
    bash "$APP_DIR/bin/jujin-agent.sh" start "$PORT" >/dev/null 2>&1 || true
    for _ in $(seq 1 60); do
        if healthy; then break; fi
        sleep 1
    done
    if ! healthy; then
        echo "启动超时 —— 看日志: tail -50 $HOME/.jujin-agent/logs/stdout.log" >&2
        exit 1
    fi
    echo "已就绪 ✓"
    echo "首次使用：在 TUI 输入 /setup（Web: http://127.0.0.1:$PORT/setup）"
fi

# 真终端才进 TUI；管道/重定向场景给可读提示（避免看起来像卡住）
if [ ! -t 0 ]; then
    echo "提示: 当前 stdin 不是终端，交互会异常。请在自己的终端里直接运行 ./bin/tui.sh" >&2
fi

exec java -cp "$JAR" com.jujin.agent.cli.TuiMain \
    --base "http://127.0.0.1:$PORT" --account "$ACCOUNT" --session "$SESSION"
