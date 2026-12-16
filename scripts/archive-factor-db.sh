#!/bin/bash
# 把 factor.db **副本**按年拆分归档（compact → archive → verify），源库只读。
#
# 用法:
#   scripts/archive-factor-db.sh --source <factor.db> --target-dir <新目录> [--keep-years=2]
#
# 约定:
#   - --source 只读：脚本前后算 sha256 对比；
#   - --target-dir 必须不存在或为空；产物：<target>/factor.db + <target>/factor-archive/；
#   - 流程：复制源库 → compact（旧 JSON → v2）→ archive（按年归档+校验）
#           → **默认清理活动库残留 JSON 并 VACUUM**（活动库真正瘦身）；
#   - --keep-active-json：显式保留活动库 keep-years 的旧 JSON（回滚用，体积大）；
#   - --skip-compact：源已是 compact 过的副本时跳过重新编码（只复验/清理）；
#   - 清理后 factor.store.read=json 不适用于已归档/已清理年份；auto/v2 正常。
#   - 不要在真实数据根上运行（会删除活动库里的行）。
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"

SRC=""
TARGET_DIR=""
KEEP_YEARS=2
PROBE=""
SKIP_COMPACT=0
KEEP_ACTIVE_JSON=0
while [ $# -gt 0 ]; do
    case "$1" in
        --source) SRC="${2:-}"; shift 2 ;;
        --source=*) SRC="${1#--source=}"; shift ;;
        --target-dir) TARGET_DIR="${2:-}"; shift 2 ;;
        --target-dir=*) TARGET_DIR="${1#--target-dir=}"; shift ;;
        --keep-years) KEEP_YEARS="${2:-}"; shift 2 ;;
        --keep-years=*) KEEP_YEARS="${1#--keep-years=}"; shift ;;
        --probe) PROBE="${2:-}"; shift 2 ;;
        --probe=*) PROBE="${1#--probe=}"; shift ;;
        --skip-compact) SKIP_COMPACT=1; shift ;;
        --keep-active-json) KEEP_ACTIVE_JSON=1; shift ;;
        -h|--help)
            sed -n '2,12p' "$0" | sed 's/^# \{0,1\}//'
            exit 0 ;;
        *) echo "未知参数: $1" >&2; exit 2 ;;
    esac
done

[ -n "$SRC" ] && [ -n "$TARGET_DIR" ] || { echo "必须同时给 --source 与 --target-dir" >&2; exit 2; }
[ -f "$SRC" ] || { echo "源库不存在: $SRC" >&2; exit 2; }
TARGET_PARENT="$(dirname "$TARGET_DIR")"
mkdir -p "$TARGET_PARENT"
TARGET_LOCK="${TARGET_DIR}.lock"
mkdir "$TARGET_LOCK" 2>/dev/null || { echo "目标正在被另一个归档任务使用（或存在残留锁）: $TARGET_LOCK" >&2; exit 2; }
trap 'rmdir "$TARGET_LOCK" 2>/dev/null || true' EXIT
if [ -e "$TARGET_DIR" ]; then
    if [ ! -d "$TARGET_DIR" ] || [ -n "$(ls -A "$TARGET_DIR" 2>/dev/null)" ]; then
        echo "目标已存在且非空（默认不覆盖）: $TARGET_DIR" >&2; exit 2
    fi
fi

SRC_ABS="$(cd "$(dirname "$SRC")" && pwd)/$(basename "$SRC")"
mkdir -p "$TARGET_DIR"
TARGET_ABS="$(cd "$TARGET_DIR" && pwd)"
[ "$(dirname "$SRC_ABS")" = "$TARGET_ABS" ] && [ "$(basename "$SRC_ABS")" = "factor.db" ] \
    && { echo "源与目标相同：归档必须在副本上进行" >&2; exit 2; }

sha256_of() {
    if command -v shasum >/dev/null 2>&1; then shasum -a 256 "$1" | awk '{print $1}';
    else sha256sum "$1" | awk '{print $1}'; fi
}

SRC_SHA_BEFORE="$(sha256_of "$SRC_ABS")"
cp -p "$SRC_ABS" "$TARGET_ABS/factor.db"
for suffix in -wal -shm; do
    [ -f "$SRC_ABS$suffix" ] && cp -p "$SRC_ABS$suffix" "$TARGET_ABS/factor.db$suffix" || true
done
TARGET_BYTES_BEFORE=$(wc -c <"$TARGET_ABS/factor.db" | tr -d ' ')
echo "== 已复制源库到 $TARGET_ABS/factor.db（$TARGET_BYTES_BEFORE 字节）"

JAR="$ROOT/jujin-local/local-app/target/jujin-agent.jar"
if [ ! -f "$JAR" ] \
   || ! unzip -l "$JAR" 2>/dev/null | grep -q "FactorCompactTool.class" \
   || ! unzip -l "$JAR" 2>/dev/null | grep -q "FactorArchiveTool.class"; then
    echo "== 工具 jar 缺失或版本过旧，先构建（skipFrontend）…"
    (cd "$ROOT" && mvn -q -DskipTests -DskipFrontend=true -pl jujin-local/local-app -am package)
fi

if [ "$SKIP_COMPACT" = "1" ]; then
    echo "== 1/2 compact：跳过（--skip-compact，源已是 compact 过的副本），只复验"
    java -cp "$JAR" com.jujin.agent.app.tools.FactorCompactTool \
        "--db=$TARGET_ABS/factor.db" --verify --skip-compact
else
    echo "== 1/2 compact：旧 JSON → v2"
    java -cp "$JAR" com.jujin.agent.app.tools.FactorCompactTool \
        "--db=$TARGET_ABS/factor.db" --verify
fi

echo "== 2/2 archive：按年归档（keep-years=$KEEP_YEARS）+ 校验"
PROBE_ARGS=()
[ -n "$PROBE" ] && PROBE_ARGS+=("--probe=$PROBE")
java -cp "$JAR" com.jujin.agent.app.tools.FactorArchiveTool \
    "--db=$TARGET_ABS/factor.db" "--archive-dir=$TARGET_ABS/factor-archive" \
    "--keep-years=$KEEP_YEARS" --verify "${PROBE_ARGS[@]}"

# ── 验收：归档年份在活动库里必须"零残留"（旧 JSON + v2 行都删掉），活动库只剩活动年份 ──
ACTIVE_DB="$TARGET_ABS/factor.db"
ARCHIVE_DIR="$TARGET_ABS/factor-archive"
ARCHIVED_YEARS=$(ls "$ARCHIVE_DIR"/factor-*.db 2>/dev/null \
    | sed -E 's/.*factor-([0-9]{4})\.db/\1/' | sort -u)
echo "== 验收：归档年份 = $(echo $ARCHIVED_YEARS | tr '\n' ' ')"
for y in $ARCHIVED_YEARS; do
    j=$(sqlite3 "$ACTIVE_DB" "SELECT COUNT(*) FROM precomputed_factors WHERE substr(as_of,1,4)='$y'")
    v=$(sqlite3 "$ACTIVE_DB" "SELECT COUNT(*) FROM precomputed_factors_v2 WHERE substr(as_of,1,4)='$y'")
    jt=$(sqlite3 "$ACTIVE_DB" "SELECT COUNT(*) FROM tech_indicators WHERE substr(as_of,1,4)='$y'")
    vt=$(sqlite3 "$ACTIVE_DB" "SELECT COUNT(*) FROM tech_indicators_v2 WHERE substr(as_of,1,4)='$y'")
    if [ "$j$v$jt$vt" != "0000" ]; then
        echo "ERROR: 归档年 $y 仍在活动库有行（json=$j / v2=$v / tech-json=$jt / tech-v2=$vt）" >&2
        exit 1
    fi
    echo "   ✓ $y 年活动库残留: json=0 v2=0 tech-json=0 tech-v2=0"
done

ACTIVE_YEARS_CSV=$(python3 - "$ARCHIVE_DIR/manifest.json" <<'PY'
import json, sys
m = json.load(open(sys.argv[1]))
print(",".join(str(y) for y in m.get("activeYears", [])))
PY
)
echo "== 验收：活动库只保留活动年份 = $ACTIVE_YEARS_CSV"
while IFS= read -r y; do
    [ -z "$y" ] && continue
    case ",$ACTIVE_YEARS_CSV," in
        *",$y,"*) ;;
        *) echo "ERROR: 活动库仍含非活动年份 $y（manifest.activeYears=$ACTIVE_YEARS_CSV）" >&2; exit 1 ;;
    esac
done < <(sqlite3 "$ACTIVE_DB" "SELECT DISTINCT substr(as_of,1,4) FROM precomputed_factors_v2 UNION SELECT DISTINCT substr(as_of,1,4) FROM tech_indicators_v2 UNION SELECT DISTINCT substr(as_of,1,4) FROM precomputed_factors UNION SELECT DISTINCT substr(as_of,1,4) FROM tech_indicators")
echo "   ✓ 活动库年份均属于 manifest.activeYears"

if [ "$KEEP_ACTIVE_JSON" = "1" ]; then
    echo "== --keep-active-json：保留活动库 keep-years 的旧 JSON（体积较大，仅回滚用）"
else
    echo "== 3/3 清理活动库旧 JSON + VACUUM（只删已有 v2 对应的行，失败不删）"
    java -cp "$JAR" com.jujin.agent.app.tools.FactorCompactTool \
        "--db=$ACTIVE_DB" --skip-compact --verify --purge-json --vacuum

    json_rows=$(sqlite3 "$ACTIVE_DB" "SELECT COUNT(*) FROM precomputed_factors")
    json_tech=$(sqlite3 "$ACTIVE_DB" "SELECT COUNT(*) FROM tech_indicators")
    v2_rows=$(sqlite3 "$ACTIVE_DB" "SELECT COUNT(*) FROM precomputed_factors_v2")
    v2_tech=$(sqlite3 "$ACTIVE_DB" "SELECT COUNT(*) FROM tech_indicators_v2")
    if [ "$json_rows" != "0" ] || [ "$json_tech" != "0" ]; then
        echo "ERROR: 清理后活动库仍有旧 JSON 行（factor=$json_rows tech=$json_tech）" >&2
        exit 1
    fi
    [ "$v2_rows" -gt 0 ] || { echo "ERROR: 活动库 v2 为空，清理异常" >&2; exit 1; }
    echo "   ✓ 活动库 JSON=0；v2=$v2_rows / tech-v2=$v2_tech"
fi

echo "== 验收：活动库 $TARGET_BYTES_BEFORE → $(wc -c <"$ACTIVE_DB" | tr -d ' ') 字节；归档文件："
ls -la "$ARCHIVE_DIR"/factor-*.db 2>/dev/null || true
TOTAL_ARCHIVE=$(du -sk "$ARCHIVE_DIR"/factor-*.db 2>/dev/null | awk '{s+=$1} END {print s+0}')
ACTIVE_KB=$(du -sk "$ACTIVE_DB" | awk '{print $1}')
echo "== 合计：活动库 ${ACTIVE_KB}KB + 归档 ${TOTAL_ARCHIVE}KB ≈ $(( (ACTIVE_KB + TOTAL_ARCHIVE) / 1024 ))MB"

SRC_SHA_AFTER="$(sha256_of "$SRC_ABS")"
if [ "$SRC_SHA_BEFORE" != "$SRC_SHA_AFTER" ]; then
    echo "ERROR: 源库被修改了（sha256 变化）—— 这是工具缺陷，请立即停止并检查" >&2
    exit 1
fi
echo "== 源库未修改（sha256 $SRC_SHA_BEFORE）"
echo "== 目标布局:"
ls -la "$TARGET_ABS" "$TARGET_ABS/factor-archive"
