# 备份与恢复 Runbook

## 1. 需要备份什么

| 数据 | 位置 | 是否必须 |
|---|---|---|
| 账户私有库 | `$JJ_HOME/accounts/*/account.db` | 必须 |
| 会话/日志/产物 | `$JJ_HOME` | 必须 |
| Cloud PostgreSQL | `JJ_CLOUD_POSTGRES_URL` | 必须 |
| 共享对象卷 | `agent.object.root` | 使用文件对象存储时必须 |
| SQLite 公开数据 | 本地部署 `JJ_DATA` | 建议；可按数据版本重建 |
| factor archive | `JJ_DATA/factor-archive` | 建议 |

对象存储备份必须同时包含：

```text
<object-root>/...
<object-root>/.meta/...
```

`.meta` 保存 SHA-256、size、contentType；只备份对象文件会丢失损坏检测依据。

## 2. 建议策略

### PostgreSQL

- 每日全量 `pg_dump`；
- 保留至少 7 个日备份 + 4 个周备份；
- 大库使用 `pg_basebackup` / 云数据库快照；
- 备份完成做一次 `pg_restore --list` 校验。

### 共享对象卷

推荐快照 + 增量文件备份：

```bash
rsync -a --delete /mnt/jujin/objects/ /backup/jujin-objects/
```

如果存储支持快照，优先使用：

```text
NFS/EFS/CephFS snapshot
```

### 本地 SQLite

本地停止写入后做一致性快照：

```text
VACUUM INTO backup.db
```

或复制已关闭的数据库文件；不要复制正在写的 SQLite 文件。

## 3. 恢复顺序

```text
1. 恢复 PostgreSQL
2. 恢复共享对象卷（含 .meta）
3. 恢复账户私有库 / 会话 / 产物
4. 启动 Cloud Worker
5. 启动 Cloud API / BFF
6. 执行对象审计、数据就绪检查和冒烟请求
```

Cloud Worker 应先启动，让 durable job lease 恢复和清理逻辑先就位，再开放 API 流量。

## 3.1 对象卷恢复演练

可重复执行：

```bash
scripts/restore-drill.sh /mnt/jujin/objects /tmp/jujin-restore-drill
```

脚本会：

```text
rsync source → backup
rsync backup → restored
逐文件比较 source/restored
校验 .meta 中的 SHA-256
失败非零退出
```

注意：该脚本只覆盖共享对象卷，不替代 PostgreSQL `pg_dump/pg_restore` 演练。

## 3.2 PostgreSQL 恢复演练

需要 PostgreSQL 客户端工具：

```text
pg_dump
pg_restore
psql
```

执行：

```bash
export JJ_DRILL_SOURCE_DSN='postgresql://user:pass@host:5432/jujin'
export JJ_DRILL_ADMIN_DSN='postgresql://user:pass@host:5432/postgres'

scripts/postgres-restore-drill.sh
```

脚本会：

```text
pg_dump 源库
  → 创建临时库 jujin_restore_drill_*
  → pg_restore
  → 查询 information_schema / cloud_data_version
  → 默认删除临时库
```

安全边界：

- 不覆盖源库；
- 临时库名带时间戳和 PID；
- 失败也会通过 trap 清理临时库；
- 设置 `JJ_DRILL_KEEP=1` 可保留临时库排障；
- 脚本只做基础结构与版本表校验，完整 smoke test 另行执行。
- 如果云数据库禁止临时库直连，可通过 `JJ_DRILL_RESTORE_DSN` 指定可访问的临时库连接。

## 4. 对象恢复后校验

```bash
mvn -pl jujin-agent-storage exec:java \
  -Dexec.mainClass=com.jujin.agent.storage.object.ObjectStorageAuditApp \
  -Dexec.args="--root /mnt/jujin/objects"
```

要求：

```text
healthy=true
corrupt=0
orphanMetadata=0
```

`missingMetadata` 对历史对象可能非 0；新对象应尽量为 0。

## 4.1 恢复后自动 smoke

服务启动后：

```bash
export JJ_SMOKE_BASE_URL='https://agent.example.com'
export JJ_SMOKE_TOKEN='...'   # 可选，有鉴权时检查 /api/scheduler
scripts/restore-smoke.sh
```

脚本检查：

```text
/healthz status=ok
/api/scheduler leader=true, mode=auto, tasks 非空, recentRuns 存在（配置 token 时）
```

失败非零退出，可直接接入发布/恢复流水线。

## 5. 恢复后冒烟

- `/healthz`；
- BFF chat/stream 契约；
- 一次小规模诊断；
- 回测结果读取；
- batch score 读取；
- `CloudStorageStatsApp` 输出（含 bucket 级 objects/bytes）；
- cleanup 调度中的对象容量 critical/warning 告警；
- `CloudDataRetentionApp --dry-run` 不应删除 active。

## 6. 回收站

对象删除默认进入 `<root>/.trash/`，可用 `ObjectStorageRestoreApp --list` 查看、
`--restore "bucket|key|id"` 恢复（目标已存在时拒绝覆盖）。
恢复演练后应确认回收站清理策略：

```bash
ObjectStorageTrashApp --root /mnt/jujin/objects --older-than-days 30
```

备份时 `.trash` 是否保留按合规策略决定；通常不进入长期备份。

## 7. 注意

- 不要在 API/Worker 仍写入时恢复数据库；
- 不要把 `agent.object.root` 指向每个 Pod 自己的临时盘；
- 不要只恢复 PG 而遗漏 `.meta`；
- 恢复后先跑 `--dry-run`，再执行实际 cleanup；
- 生产迁移前至少做一次完整恢复演练。
