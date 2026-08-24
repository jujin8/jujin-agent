#!/bin/bash
# fa — jujin-agent CLI
# 用法: fa <命令> [参数...]
#
# 自动检测 agent 端口（~/.jujin-agent/runtime/agent.port）
# 可通过 FA_API_URL 覆盖: http://host:port/api
# jar 来源: 优先开发模式 target 最新 jar, 否则部署 jar (~/.jujin-agent/bin/fa.jar)

set -e

APP_DIR="$(cd "$(dirname "$0")/.." && pwd)"
PORT_FILE="$HOME/.jujin-agent/runtime/agent.port"

# 自动检测 agent 端口（~/.jujin-agent/runtime/agent.port）；端口不健康则回退默认 8080
if [ -z "$FA_API_URL" ] && [ -f "$PORT_FILE" ]; then
    PORT=$(cat "$PORT_FILE")
    if curl -sf -m 2 "http://localhost:$PORT/healthz" >/dev/null 2>&1; then
        export FA_API_URL="http://localhost:$PORT/api"
    fi
fi

# 开发模式: target 最新版本 CLI jar（ls 按字典序，tail 取最高版本号）; 部署模式: ~/.jujin-agent/bin/fa.jar
JAR="$(ls "$APP_DIR"/jujin-agent-cli/target/jujin-agent-cli-*.jar 2>/dev/null | grep -Ev -- '-(sources|javadoc)\.jar$' | tail -1)"
if [ -z "$JAR" ]; then
    JAR="$HOME/.jujin-agent/bin/fa.jar"
    [ -f "$JAR" ] || { echo "错误: $JAR 不存在，请先构建部署"; exit 1; }
fi

exec java -Dfile.encoding=UTF-8 -jar "$JAR" "$@"
