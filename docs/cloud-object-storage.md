# Cloud 对象存储边界

Cloud 当前只有两种对象后端：

```text
S3/OSS（agent.object.type=s3 或配置 endpoint）
PostgreSQL cloud_object（默认，无 S3 时的兜底）
```

不再支持本地文件卷作为 cloud 运行时后端；`FileObjectStorage` 只属于 local 版。
对象存储接口仍是 `ObjectStoragePort`，后续接 S3/MinIO 不需要改调用方。

## 单对象大小上限

PostgreSQL 后端默认单对象 **8 MiB**，按报告/正文/JSON 的实际场景收紧：

```bash
-Dagent.object.max-bytes=8388608
```

`put` / `putStream` 超限直接抛 `IOException`。报告、JSON、回测结果适合放 PG；
对象内容使用 TOAST，当前列压缩为 LZ4（V35），小文本不额外压缩，大文本解压更快。

## 列举与分页

`ObjectStoragePort.list(bucket, prefix)` 保留“返回全部”的旧语义；大 bucket 使用四参
`list(bucket, prefix, limit, offset)`（默认上限 5000）：

- `PostgresObjectStorage` 走 SQL `ORDER BY object_key LIMIT/OFFSET`；
- `S3ObjectStorage` 走 ListObjectsV2 `max-keys` + `continuation-token`，只翻页到
  `offset+limit` 覆盖的位置，不拉全 bucket；
- `CloudObjectStorage` 会把四参调用直接委托给当前后端（不再先取全量再内存切片）；
- local `FileObjectStorage` 四参按 modifiedAt 降序/同时间 key 升序分页，遍历目录时只用
  有界堆保留 `offset + limit` 条候选；`InMemoryObjectStorage` 四参直接过滤/排序/分页。
  二参 `list(bucket, prefix)` 仍返回全部，只保留兼容语义。

## 归档与清理

生命周期：

```text
cloud_object（live）
  -- updated_at 超过 live-days --> cloud_object_archive
  -- archived_at 超过 archive-days --> 删除归档
```

配置项（默认关闭，避免未经确认删除历史对象）：

```text
agent.object.retention.enabled=false
agent.object.retention.live-days=180
agent.object.retention.archive-days=730
agent.object.retention.batch-size=500
agent.object.retention.interval-minutes=1440
```

开启后由 `CloudObjectArchiver` 每日选主执行；只对 PostgreSQL 后端生效。
归档表是 `cloud_object_archive`（migration V33），保留原对象字节、类型和时间。

手工执行：

```bash
# 先 dry-run 看将处理多少
java -cp <cloud-classpath> com.jujin.agent.cloud.ops.CloudObjectRetentionApp --dry-run

# 真正归档并清理
java -cp <cloud-classpath> com.jujin.agent.cloud.ops.CloudObjectRetentionApp \
  --live-days 180 --archive-days 730 --batch 500

# 从归档恢复最新版本
java -cp <cloud-classpath> com.jujin.agent.cloud.ops.CloudObjectRetentionApp \
  --restore reports/2025-01-01/abc.json
```

`--restore` 的格式是 `bucket/key`。归档操作在单个事务内完成“复制到 archive →
删除 live”，多副本通过 `cloud_archive_lease` 选主。

### 启用前的最小检查

1. 先看 live/archive/oversized：

```bash
java -cp <cloud-classpath> com.jujin.agent.cloud.ops.CloudStorageStatsApp
```

2. 用相同参数 dry-run，确认 archived/purged 数量符合预期：

```bash
java -cp <cloud-classpath> com.jujin.agent.cloud.ops.CloudObjectRetentionApp   --live-days 180 --archive-days 730 --dry-run
```

3. 再设置：

```text
agent.object.retention.enabled=true
```

4. 归档任务日志会输出：

```text
[cloud] 对象归档完成 archived=... purged=... oversized=...（owner=...）
```

5. 跑完后再次对比 `liveCount/archiveCount/totalBytes`，并抽样恢复一份旧报告确认可用。
   多副本环境下同一轮只有一个副本持有 `cloud_archive_lease`，不会重复处理。

## 运维概览

`CloudStorageStatsApp` 同时输出 live、archive 和 total：

```text
objects backend=postgres liveCount=... liveBytes=...
        archiveCount=... archiveBytes=... totalCount=... totalBytes=...
        storedBytes=... archiveStoredBytes=...
        oversized=... archiveOversized=...
  type=text/markdown; charset=utf-8 objects=... rawBytes=... storedBytes=...
```

`oversized` / `archiveOversized` 是相对**当前** `agent.object.max-bytes` 的超限对象数；
调小上限后可以先用它识别历史大对象。

`objectBuckets` 仍只展开 live 表的 bucket；归档按全局总量统计，避免运维为归档
单独跑 SQL。S3 后端不做全量对象遍历，`live/total` 输出 `-1`。

LZ4 只对超过 TOAST 阈值的对象生效；已有对象在 `VACUUM FULL`/表重写后才按 LZ4
重新压缩，新写入立即使用。

新报告只存 Markdown，HTML 在 `ReportStore.bodyOf` 读取时渲染；对象表中不再为
每份报告保存两份正文。

归档任务和 `restore` 也按当前上限执行：超过上限的 live 对象不会被搬进归档，
归档对象恢复时会被拒绝，不会把超大对象重新写回 live 表。
