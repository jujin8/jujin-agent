#!/usr/bin/env bash
set -euo pipefail

# 安全恢复演练：只恢复到临时数据库，不触碰源库。
# 必填：
#   JJ_DRILL_SOURCE_DSN  postgresql://user:pass@host:5432/jujin
#   JJ_DRILL_ADMIN_DSN   postgresql://user:pass@host:5432/postgres
# 可选：
#   JJ_DRILL_RESTORE_DSN 临时库连接（默认由 ADMIN_DSN 替换库名推导）
#   JJ_DRILL_KEEP=1      保留临时库（默认删除）
#   JJ_DRILL_DUMP        指定 dump 文件路径

if [ -z "${JJ_DRILL_SOURCE_DSN:-}" ] || [ -z "${JJ_DRILL_ADMIN_DSN:-}" ]; then
  echo "需要 JJ_DRILL_SOURCE_DSN 和 JJ_DRILL_ADMIN_DSN" >&2
  exit 2
fi

for cmd in pg_dump pg_restore psql; do
  if ! command -v "$cmd" >/dev/null 2>&1; then
    echo "缺少命令: $cmd" >&2
    exit 2
  fi
done

DB_NAME="jujin_restore_drill_$(date +%Y%m%d%H%M%S)_$$"
DUMP=""
AUTO_DUMP=0
if [ -n "${JJ_DRILL_RESTORE_DSN:-}" ]; then
  RESTORE_DSN="$JJ_DRILL_RESTORE_DSN"
else
  RESTORE_DSN=$(printf '%s' "$JJ_DRILL_ADMIN_DSN" \
    | sed -E "s#/[^/?#]+([?].*)?\$#/${DB_NAME}\\1#")
  if [ "$RESTORE_DSN" = "$JJ_DRILL_ADMIN_DSN" ]; then
    echo "无法从 JJ_DRILL_ADMIN_DSN 推导临时库连接（应类似 .../postgres）" >&2
    exit 2
  fi
fi

cleanup() {
  if [ -n "$DUMP" ] && [ "$AUTO_DUMP" = "1" ] && [ "${JJ_DRILL_KEEP:-0}" != "1" ]; then
    rm -f "$DUMP" || true
  fi
  if [ "${JJ_DRILL_KEEP:-0}" = "1" ]; then
    echo "[pg-restore-drill] keep temp db: $DB_NAME" >&2
    return
  fi
  psql "$JJ_DRILL_ADMIN_DSN" -v ON_ERROR_STOP=1 -q \
    -c "DROP DATABASE IF EXISTS \"$DB_NAME\"" >/dev/null 2>&1 || true
}
trap cleanup EXIT

if [ -n "${JJ_DRILL_DUMP:-}" ]; then
  DUMP="$JJ_DRILL_DUMP"
else
  DUMP="$(mktemp -t jujin-restore-drill.XXXXXX.dump)"
  AUTO_DUMP=1
fi

echo "[pg-restore-drill] dump source"
pg_dump --format=custom --no-owner --no-privileges \
  --file="$DUMP" "$JJ_DRILL_SOURCE_DSN"

echo "[pg-restore-drill] create temp db: $DB_NAME"
psql "$JJ_DRILL_ADMIN_DSN" -v ON_ERROR_STOP=1 -q \
  -c "CREATE DATABASE \"$DB_NAME\""

echo "[pg-restore-drill] restore dump"
pg_restore --no-owner --no-privileges \
  --dbname="$RESTORE_DSN" "$DUMP"

echo "[pg-restore-drill] basic checks"
psql "$RESTORE_DSN" -v ON_ERROR_STOP=1 -qAt -c "SELECT 1" >/dev/null
tables=$(psql "$RESTORE_DSN" -v ON_ERROR_STOP=1 -qAt \
  -c "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema = 'public'")
if [ "${tables:-0}" -le 0 ]; then
  echo "恢复后 public schema 没有表" >&2
  exit 1
fi
version=$(psql "$RESTORE_DSN" -v ON_ERROR_STOP=1 -qAt \
  -c "SELECT COUNT(*) FROM cloud_data_version" 2>/dev/null || echo "n/a")
echo "[pg-restore-drill] tables=$tables cloud_data_version=$version"

echo "[pg-restore-drill] OK"
