#!/bin/bash
# 旧 5 库布局 → 四库布局的**副本迁移**（源目录只读）。
#
# 用法:
#   scripts/migrate-four-db.sh --source <旧数据根> --target <新数据根>
#
# 约定:
#   - **前提：先停 app**（让 SQLite checkpoint 掉 -wal）；工具默认拒绝仍有 -wal/-shm 的源，
#     确认可用只读一致快照时加 --allow-live-source；
#   - --target 必须不存在或为空目录（默认不覆盖任何已有文件）；
#   - 源目录只读：脚本迁移前后对源库文件算 sha256，任何变化都会报错退出；
#   - 只在副本上执行：不要把 --target 指回源目录；
#   - 工具 jar 缺失时自动构建（skipFrontend）。
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"

SRC=""
TARGET=""
ALLOW_LIVE=""
while [ $# -gt 0 ]; do
    case "$1" in
        --source) SRC="${2:-}"; shift 2 ;;
        --source=*) SRC="${1#--source=}"; shift ;;
        --target) TARGET="${2:-}"; shift 2 ;;
        --target=*) TARGET="${1#--target=}"; shift ;;
        --allow-live-source) ALLOW_LIVE="--allow-live-source"; shift ;;
        -h|--help)
            sed -n '2,12p' "$0" | sed 's/^# \{0,1\}//'
            exit 0 ;;
        *) echo "未知参数: $1" >&2; exit 2 ;;
    esac
done

[ -n "$SRC" ] && [ -n "$TARGET" ] || { echo "必须同时给 --source 与 --target" >&2; exit 2; }
[ -d "$SRC" ] || { echo "源数据根不存在: $SRC" >&2; exit 2; }
[ -f "$SRC/quote.db" ] || { echo "源数据根缺少 quote.db: $SRC" >&2; exit 2; }

SRC_ABS="$(cd "$SRC" && pwd)"
mkdir -p "$TARGET"
TARGET_ABS="$(cd "$TARGET" && pwd)"
[ "$SRC_ABS" != "$TARGET_ABS" ] || { echo "源与目标相同：必须迁到新目录" >&2; exit 2; }

sha256_of() {
    if command -v shasum >/dev/null 2>&1; then shasum -a 256 "$1" | awk '{print $1}';
    else sha256sum "$1" | awk '{print $1}'; fi
}

SOURCE_DBS=(quote.db factor.db fundamental.db event.db snapshot.db)
hash_sources() {
    local out=""
    for db in "${SOURCE_DBS[@]}"; do
        [ -f "$SRC_ABS/$db" ] && out+="$db:$(sha256_of "$SRC_ABS/$db") "
    done
    echo "$out"
}

BEFORE="$(hash_sources)"
echo "== 源库指纹（迁移前）: $BEFORE"

JAR="$ROOT/jujin-local/local-app/target/jujin-agent.jar"
if [ ! -f "$JAR" ] || ! unzip -l "$JAR" 2>/dev/null | grep -q "FourDbMigrate.class"; then
    echo "== 工具 jar 缺失或版本过旧，先构建（skipFrontend）…"
    (cd "$ROOT" && mvn -q -DskipTests -DskipFrontend=true -pl jujin-local/local-app -am package)
fi

LIVE_WAL=""
for db in quote.db factor.db fundamental.db event.db snapshot.db; do
    if [ -f "$SRC_ABS/$db-wal" ] && [ -s "$SRC_ABS/$db-wal" ] || [ -f "$SRC_ABS/$db-shm" ]; then
        LIVE_WAL+="$db "
    fi
done
if [ -n "$LIVE_WAL" ]; then
    echo "⚠ 检测到未 checkpoint 的 WAL（$LIVE_WAL）——源 app 可能仍在运行。"
    echo "  请先停止 app 再迁移；如确认要用只读一致快照，请加 --allow-live-source。"
fi

java -cp "$JAR" com.jujin.agent.app.tools.FourDbMigrate \
    "--source=$SRC_ABS" "--target=$TARGET_ABS" $ALLOW_LIVE

AFTER="$(hash_sources)"
if [ "$BEFORE" != "$AFTER" ]; then
    echo "ERROR: 源库被修改了（sha256 变化）—— 这是工具缺陷，请立即停止并检查" >&2
    exit 1
fi
echo "== 源库未修改（sha256 一致）"
echo "== 目标布局:"
ls -la "$TARGET_ABS"
