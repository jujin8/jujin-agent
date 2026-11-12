#!/usr/bin/env bash
# 应用 jujin8 的 pg_hba 规则，并保留可回滚备份。
# 默认不动 listen_addresses；云部署前另行修改并确认防火墙。
set -euo pipefail
DATA="${PGDATA:-/opt/homebrew/var/postgresql@18}"
HERE="$(cd "$(dirname "$0")" && pwd)"
STAGED="$HERE/pg_hba.conf.jujin8-app"
CURRENT="$DATA/pg_hba.conf"
BACKUP="$CURRENT.bak-$(date +%Y%m%d-%H%M%S)"

[ -f "$STAGED" ] || { echo "缺少 staged 文件: $STAGED" >&2; exit 1; }
[ -f "$CURRENT" ] || { echo "找不到 pg_hba.conf: $CURRENT" >&2; exit 1; }

cp -p "$CURRENT" "$BACKUP"
install -m 600 "$STAGED" "$CURRENT"
/opt/homebrew/opt/postgresql@18/bin/pg_ctl reload -D "$DATA" >/dev/null
echo "已应用 pg_hba 规则"
echo "回滚备份: $BACKUP"
echo "回滚命令: bash $HERE/rollback-jujin8-hba.sh '$BACKUP'"
