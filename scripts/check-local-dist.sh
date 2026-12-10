#!/bin/bash
# 单机分发包 smoke：验证新的安装布局（jar 在 bin/，公开数据在 安装目录/data）。
#
# 数据根断言：
#   - 默认数据根是 $DIST/data，不是 $JJ_HOME/data，也不是 $DIST/bin/data；
#   - $DIST/data 不存在或为空目录 → 不设 JJ_DATA 启动，断言 $DIST/data/quote.db 生成，
#     退出时只清理这次测试写入的内容并保留空 data/ 目录；
#   - $DIST/data 已初始化（本机真实数据）→ 改用临时 JJ_DATA，避免写入真实库；
#   - $DIST/data 非空但未初始化（可能是用户自己的文件）→ 同样改用临时 JJ_DATA，
#     不写入、不删除，退出后内容必须原样保留；
#   - 重启后数据仍在；$DIST/bin/data 不出现；
#   - 显式 JJ_DATA 优先（help 解析 + 真实启动两种用例；安装目录 data 为空时也不能挡住 JJ_DATA）；
#   - 旧发行包遗留的 $JJ_HOME/data 已初始化时启动器回退使用旧根。
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
DIST="${1:-$ROOT/local_dist}"
START="$DIST/bin/jujin-agent.sh"
DIST_DATA="$DIST/data"
[ -x "$START" ] || { echo "ERROR: 缺少可执行的 ${START}（先跑 scripts/build-local-dist.sh）" >&2; exit 1; }

data_initialized() {
    [ -d "$1" ] || return 1
    [ -f "$1/.jujin-data-root" ] && return 0
    local db
    for db in quote.db reference.db factor.db fundamental.db event.db snapshot.db; do
        [ -f "$1/$db" ] && return 0
    done
    return 1
}

TMP="$(mktemp -d "${TMPDIR:-/tmp}/jujin-dist-check.XXXXXX")"
export JJ_HOME="$TMP/home"
unset JJ_DATA PORT TUI_API_URL OPEN_BROWSER
mkdir -p "$JJ_HOME"

# $DIST/data 只读保护：只有「不存在 / 空目录」才允许走默认数据根测试。
# 其余情况（已初始化，或非空但未初始化 = 内容未知）一律用临时 JJ_DATA，不写不删。
DATA_DIR="$DIST_DATA"
CLEAN_DIST_DATA=0
PROTECT_DIST_DATA=0
DIST_DATA_BEFORE=""
if [ ! -e "$DIST_DATA" ]; then
    CLEAN_DIST_DATA=1
    echo "→ $DIST_DATA 不存在，本次直接验证默认数据根"
elif [ ! -d "$DIST_DATA" ]; then
    export JJ_DATA="$TMP/data"
    DATA_DIR="$JJ_DATA"
    PROTECT_DIST_DATA=1
    echo "→ $DIST_DATA 不是目录，本次改用临时 JJ_DATA=${DATA_DIR}（不写入、不删除）"
elif [ -z "$(ls -A "$DIST_DATA" 2>/dev/null)" ]; then
    CLEAN_DIST_DATA=1
    echo "→ $DIST_DATA 是空目录，本次直接验证默认数据根"
elif data_initialized "$DIST_DATA"; then
    export JJ_DATA="$TMP/data"
    DATA_DIR="$JJ_DATA"
    PROTECT_DIST_DATA=1
    DIST_DATA_BEFORE="$(ls -A "$DIST_DATA" 2>/dev/null || true)"
    echo "→ $DIST_DATA 已有数据，本次改用临时 JJ_DATA=${DATA_DIR}（不写真实库）"
else
    export JJ_DATA="$TMP/data"
    DATA_DIR="$JJ_DATA"
    PROTECT_DIST_DATA=1
    DIST_DATA_BEFORE="$(ls -A "$DIST_DATA" 2>/dev/null || true)"
    echo "→ $DIST_DATA 非空但未初始化（可能是用户自己的文件），本次改用临时 JJ_DATA=${DATA_DIR}（不写入、不删除）"
fi

# 额外启动实例（显式 JJ_DATA 用例）—— 失败时也要能停掉，避免残留进程。
EXTRA_START=""
EXTRA_JJ_HOME=""

cleanup() {
    "$START" stop >/dev/null 2>&1 || true
    if [ -n "$EXTRA_START" ]; then
        JJ_HOME="$EXTRA_JJ_HOME" "$EXTRA_START" stop >/dev/null 2>&1 || true
    fi
    # 只清理这次 smoke 写入的内容，保留空 data/（它是发行包布局的一部分）。
    if [ "$CLEAN_DIST_DATA" = "1" ]; then
        rm -rf "$DIST_DATA"
        mkdir -p "$DIST_DATA"
    fi
    rm -rf "$TMP"
}
trap cleanup EXIT

fail() { echo "ERROR: $*" >&2; exit 1; }

[ ! -e "$DIST/bin/data" ] || fail "$DIST/bin/data 存在：默认数据根仍然会写进安装包的 bin/"
[ ! -e "$DIST/lib" ] || fail "$DIST/lib 存在：新布局的 jar 应在 bin/，不应再有 lib/"

# 前端 chunk 残留：Vite 产物带 hash，target/classes/frontend 未清会让同一个视图在 jar 里
# 出现多个 DataSourcesView-*.js（旧 chunk 永远删不掉）。只允许 1 个。
JAR="$DIST/bin/jujin-agent.jar"
[ -f "$JAR" ] || fail "缺少 $JAR"
FRONTEND_DS_CHUNKS="$(unzip -l "$JAR" 2>/dev/null | grep -c 'frontend/assets/DataSourcesView-.*\.js' || true)"
[ "${FRONTEND_DS_CHUNKS:-0}" = "1" ] \
    || fail "jar 内 frontend/assets/DataSourcesView-*.js 应有且仅有 1 个（实际 ${FRONTEND_DS_CHUNKS:-0}）：先删除 jujin-local/local-app/target/classes/frontend 并重新构建（scripts/build-local-dist.sh）"
"$START" start 0 >"$TMP/start.log" 2>&1 || { cat "$TMP/start.log" >&2; fail "启动失败"; }
cat "$TMP/start.log"

PORT="$(cat "$JJ_HOME/runtime/agent.port" 2>/dev/null || true)"
[ -n "$PORT" ] || fail "没有生成 runtime/agent.port"
echo "port=$PORT"
[ "$(curl -s -o /dev/null -w '%{http_code}' "http://127.0.0.1:$PORT/healthz")" = "200" ] \
    || fail "/healthz 不是 200"
[ "$(curl -s -o /dev/null -w '%{http_code}' "http://127.0.0.1:$PORT/setup")" = "200" ] \
    || fail "/setup 不是 200"
curl -sf "http://127.0.0.1:$PORT/api/setup/status" | grep -q '"available":true' \
    || fail "/api/setup/status 不可用"

for _ in $(seq 1 20); do
    [ -f "$DATA_DIR/quote.db" ] && break
    sleep 1
done
[ -f "$DATA_DIR/quote.db" ] || fail "公开数据根不在 ${DATA_DIR}（未生成 quote.db）"
[ ! -e "$DIST/bin/data" ] || fail "数据写进了 $DIST/bin/data（启动器没有设置 JJ_DATA）"

if [ "$CLEAN_DIST_DATA" = "1" ]; then
    [ -f "$DIST_DATA/quote.db" ] || fail "默认数据根不是 $DIST_DATA"
    [ ! -f "$JJ_HOME/data/quote.db" ] || fail "数据落在了私有根 $JJ_HOME/data，而不是 $DIST/data"
    echo "data root ok: ${DIST_DATA}（默认布局）"
else
    [ "$DATA_DIR" = "$TMP/data" ] || fail "显式 JJ_DATA 未生效（实际 $DATA_DIR）"
    echo "data root ok: ${DATA_DIR}（临时，真实库未写入）"
fi

"$START" stop >/dev/null
[ -f "$DATA_DIR/quote.db" ] || fail "stop 后数据文件丢失"

# 重启：同一 JJ_HOME 下必须还能起来，数据仍在。
"$START" start 0 >"$TMP/restart.log" 2>&1 || { cat "$TMP/restart.log" >&2; fail "重启失败"; }
cat "$TMP/restart.log"
PORT="$(cat "$JJ_HOME/runtime/agent.port")"
[ "$(curl -s -o /dev/null -w '%{http_code}' "http://127.0.0.1:$PORT/healthz")" = "200" ] \
    || fail "重启后 /healthz 不是 200"
[ -f "$DATA_DIR/quote.db" ] || fail "重启后数据文件丢失"
[ ! -e "$DIST/bin/data" ] || fail "重启后数据出现在 $DIST/bin/data"
"$START" stop >/dev/null

if [ "$PROTECT_DIST_DATA" = "1" ] && [ -d "$DIST_DATA" ]; then
    [ "$(ls -A "$DIST_DATA" 2>/dev/null || true)" = "$DIST_DATA_BEFORE" ] \
        || fail "$DIST_DATA 的内容在 smoke 期间被修改（已有内容不允许被写或被删）"
fi

# 启动器的数据根解析（help 不启动服务，只打印解析结果）。
resolve_root() {
    local out
    out="$("$@" help 2>/dev/null | sed -n 's/^数据根: \(.*\)（.*$/\1/p' | head -1)"
    printf '%s' "$out"
}

mkdir -p "$TMP/explicit-data"
printf 'layout=1\n' > "$TMP/explicit-data/.jujin-data-root"
EXPLICIT_ROOT="$(resolve_root env JJ_HOME="$JJ_HOME" JJ_DATA="$TMP/explicit-data" "$START")"
[ "$EXPLICIT_ROOT" = "$TMP/explicit-data" ] \
    || fail "显式 JJ_DATA 未被优先使用（解析出 ${EXPLICIT_ROOT}）"
echo "priority ok: 显式 JJ_DATA → $EXPLICIT_ROOT"

# 旧发行包：jar 曾在 lib/，数据在 ~/.jujin-agent/data。升级后应继续沿用旧数据根。
LEGACY="$TMP/legacy"
mkdir -p "$LEGACY/dist/bin" "$LEGACY/home/data"
cp -R "$DIST/bin/." "$LEGACY/dist/bin/"
printf 'layout=1\n' > "$LEGACY/home/data/.jujin-data-root"
LEGACY_ROOT="$(resolve_root env -u JJ_DATA JJ_HOME="$LEGACY/home" "$LEGACY/dist/bin/jujin-agent.sh")"
[ "$LEGACY_ROOT" = "$LEGACY/home/data" ] \
    || fail "旧包数据根回退失败（解析出 ${LEGACY_ROOT}，期望 ${LEGACY}/home/data）"
echo "legacy fallback ok: $LEGACY_ROOT"

# 真实启动：安装目录 data 为空 + 显式 JJ_DATA —— 空目录不能挡住测试数据根。
# 用 LEGACY/dist（只有 bin/，没有 data/），不碰真实 local_dist/data。
EXPLICIT_HOME="$TMP/explicit-home"
EXPLICIT_DATA="$TMP/explicit-data"
EXPLICIT_START="$LEGACY/dist/bin/jujin-agent.sh"
[ ! -e "$LEGACY/dist/data" ] || fail "用例前置失败：$LEGACY/dist/data 不应存在"
mkdir -p "$EXPLICIT_HOME"
EXTRA_START="$EXPLICIT_START"
EXTRA_JJ_HOME="$EXPLICIT_HOME"
JJ_HOME="$EXPLICIT_HOME" JJ_DATA="$EXPLICIT_DATA" "$EXPLICIT_START" start 0 \
    >"$TMP/explicit-start.log" 2>&1 \
    || { cat "$TMP/explicit-start.log" >&2; fail "显式 JJ_DATA 启动失败"; }
cat "$TMP/explicit-start.log"
PORT="$(cat "$EXPLICIT_HOME/runtime/agent.port" 2>/dev/null || true)"
[ -n "$PORT" ] || fail "显式 JJ_DATA：没有生成 runtime/agent.port"
[ "$(curl -s -o /dev/null -w '%{http_code}' "http://127.0.0.1:$PORT/healthz")" = "200" ] \
    || fail "显式 JJ_DATA：/healthz 不是 200"
for _ in $(seq 1 20); do
    [ -f "$EXPLICIT_DATA/quote.db" ] && break
    sleep 1
done
[ -f "$EXPLICIT_DATA/quote.db" ] || fail "显式 JJ_DATA 未生效（$EXPLICIT_DATA 未生成 quote.db）"
[ ! -f "$LEGACY/dist/data/quote.db" ] || fail "安装目录 data 不该被写入（显式 JJ_DATA 未优先）"
[ ! -e "$LEGACY/dist/bin/data" ] || fail "数据写进了安装目录 bin/data"
grep -qF "数据根: ${EXPLICIT_DATA}（显式 JJ_DATA，已初始化）" \
    "$TMP/explicit-start.log" || fail "启动输出没有说明数据根来自 JJ_DATA"
JJ_HOME="$EXPLICIT_HOME" JJ_DATA="$EXPLICIT_DATA" "$EXPLICIT_START" status 2>&1 \
    | grep -qF "数据根: ${EXPLICIT_DATA}（显式 JJ_DATA，已初始化）" \
    || fail "status 没有显示数据根来源"
JJ_HOME="$EXPLICIT_HOME" JJ_DATA="$EXPLICIT_DATA" "$EXPLICIT_START" stop >/dev/null
EXTRA_START=""
EXTRA_JJ_HOME=""
echo "explicit JJ_DATA with empty install data: PASS (root=$EXPLICIT_DATA)"

echo "✅ local_dist smoke 通过（数据根 ${DATA_DIR}；${DIST}/bin/data 不存在，升级不写私有根 data/）"
