#!/bin/bash
# 把 factor.db 的旧 JSON 表重编码为紧凑 v2 表（在**副本**上操作，源库只读）。
#
# 用法:
#   scripts/compact-factor-db.sh --source <factor.db> --target <新副本路径> [--verify]
#
# 约定:
#   - --source 只读：脚本先算 sha256，结束时对比；任何写操作都只会发生在 --target 上；
#   - --target 默认不覆盖：已存在就报错退出（想重来请换一个路径或自行删除）；
#   - 工具 jar 缺失时自动构建（-DskipFrontend=true，不影响前端）；
#   - 不要把它指向正在被 app 使用的真实数据根：复制一份再跑。
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"

SRC=""
TARGET=""
VERIFY=0
while [ $# -gt 0 ]; do
    case "$1" in
        --source) SRC="${2:-}"; shift 2 ;;
        --source=*) SRC="${1#--source=}"; shift ;;
        --target) TARGET="${2:-}"; shift 2 ;;
        --target=*) TARGET="${1#--target=}"; shift ;;
        --verify) VERIFY=1; shift ;;
        -h|--help)
            sed -n '2,14p' "$0" | sed 's/^# \{0,1\}//'
            exit 0 ;;
        *) echo "未知参数: $1" >&2; exit 2 ;;
    esac
done

[ -n "$SRC" ] && [ -n "$TARGET" ] || { echo "必须同时给 --source 与 --target" >&2; exit 2; }
[ -f "$SRC" ] || { echo "源库不存在: $SRC" >&2; exit 2; }
[ "$(cd "$(dirname "$SRC")" && pwd)/$(basename "$SRC")" = \
  "$(cd "$(dirname "$TARGET")" 2>/dev/null && pwd)/$(basename "$TARGET")" ] \
    && { echo "源与目标相同：源库必须保持只读" >&2; exit 2; }
[ ! -e "$TARGET" ] || { echo "目标已存在（默认不覆盖）: $TARGET" >&2; exit 2; }
mkdir -p "$(dirname "$TARGET")"
TARGET_LOCK="${TARGET}.lock"
mkdir "$TARGET_LOCK" 2>/dev/null || { echo "目标正在被另一个 compact 任务使用（或存在残留锁）: $TARGET_LOCK" >&2; exit 2; }
trap 'rmdir "$TARGET_LOCK" 2>/dev/null || true' EXIT
[ ! -e "$TARGET" ] || { echo "目标已存在（默认不覆盖）: $TARGET" >&2; exit 2; }

sha256_of() {
    if command -v shasum >/dev/null 2>&1; then shasum -a 256 "$1" | awk '{print $1}';
    else sha256sum "$1" | awk '{print $1}'; fi
}

SRC_SHA_BEFORE="$(sha256_of "$SRC")"
mkdir -p "$(dirname "$TARGET")"
cp -p "$SRC" "$TARGET"
echo "== 已复制源库到目标: $TARGET"
echo "   源大小: $(wc -c <"$SRC" | tr -d ' ') 字节；目标大小: $(wc -c <"$TARGET" | tr -d ' ') 字节"

JAR="$ROOT/jujin-local/local-app/target/jujin-agent.jar"
if [ ! -f "$JAR" ] || ! unzip -l "$JAR" 2>/dev/null | grep -q "FactorCompactTool.class"; then
    echo "== 工具 jar 缺失或版本过旧，先构建（skipFrontend）…"
    (cd "$ROOT" && mvn -q -DskipTests -DskipFrontend=true -pl jujin-local/local-app -am package)
fi

ARGS=("--db=$TARGET")
[ "$VERIFY" = "1" ] && ARGS+=("--verify")
java -cp "$JAR" com.jujin.agent.app.tools.FactorCompactTool "${ARGS[@]}"

SRC_SHA_AFTER="$(sha256_of "$SRC")"
if [ "$SRC_SHA_BEFORE" != "$SRC_SHA_AFTER" ]; then
    echo "ERROR: 源库被修改了（sha256 变化）—— 这是工具缺陷，请立即停止并检查" >&2
    exit 1
fi
echo "== 源库未修改（sha256 $SRC_SHA_BEFORE）"
echo "== 完成：$TARGET"
