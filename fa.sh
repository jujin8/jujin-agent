#!/bin/bash
# fa — jujin-agent CLI
# 用法: fa <命令> [参数...]
#
# 自动检测 agent 端口（~/.jujin-agent/runtime/agent.port）
# 可通过 FA_API_URL 覆盖: http://host:port/api

set -e

JAR="$HOME/.jujin-agent/bin/fa.jar"
PORT_FILE="$HOME/.jujin-agent/runtime/agent.port"

# 自动检测 agent 端口
if [ -z "$FA_API_URL" ] && [ -f "$PORT_FILE" ]; then
    PORT=$(cat "$PORT_FILE")
    export FA_API_URL="http://localhost:$PORT/api"
fi

[ -f "$JAR" ] || { echo "错误: $JAR 不存在，请先构建部署"; exit 1; }

exec java -jar "$JAR" "$@"
