#!/usr/bin/env bash
# 回滚 pg_hba.conf 并 reload；备份文件由 apply 脚本打印。
set -euo pipefail
DATA="${PGDATA:-/opt/homebrew/var/postgresql@18}"
if [ "$#" -ne 1 ]; then
  echo "用法: $0 <pg_hba.conf 备份文件>" >&2
  exit 2
fi
BACKUP="$1"
CURRENT="$DATA/pg_hba.conf"
[ -f "$BACKUP" ] || { echo "备份不存在: $BACKUP" >&2; exit 1; }
cp -p "$BACKUP" "$CURRENT"
/opt/homebrew/opt/postgresql@18/bin/pg_ctl reload -D "$DATA" >/dev/null
echo "已回滚 pg_hba: $BACKUP"
