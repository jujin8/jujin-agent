# Cloud 对象存储边界

Cloud 当前只有两种对象后端：

```text
S3/OSS（agent.object.type=s3 或配置 endpoint）
PostgreSQL cloud_object（默认，无 S3 时的兜底）
```

不再支持本地文件卷作为 cloud 运行时后端；`FileObjectStorage` 只属于 local 版。
对象存储接口仍是 `ObjectStoragePort`，后续接 S3/MinIO 不需要改调用方。

## 单对象大小上限

PostgreSQL 后端默认单对象 **32 MiB**，防止大文件把 `cloud_object` 和 JVM 堆拖垮：

```bash
-Dagent.object.max-bytes=33554432
```

`put` / `putStream` 超限直接抛 `IOException`。报告、JSON、回测结果适合放 PG；
超过上限的大文件应等 S3/对象存储接入，或先拆分/压缩，不能无限写入 `bytea`。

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
java -cp <cloud-classpath> com.jujin.agent.cloud.CloudObjectRetentionApp --dry-run

# 真正归档并清理
java -cp <cloud-classpath> com.jujin.agent.cloud.CloudObjectRetentionApp \
  --live-days 180 --archive-days 730 --batch 500

# 从归档恢复最新版本
java -cp <cloud-classpath> com.jujin.agent.cloud.CloudObjectRetentionApp \
  --restore reports/2025-01-01/abc.json
```

`--restore` 的格式是 `bucket/key`。归档操作在单个事务内完成“复制到 archive →
删除 live”，多副本通过 `cloud_archive_lease` 选主。

## 旧文件一次性导入

旧版 `agent.object.root` 的布局是 `<root>/<bucket>/<key>`，元数据在
`<root>/.meta/...`。迁移命令：

```bash
java -cp <cloud-classpath> com.jujin.agent.cloud.CloudObjectFileImportApp \
  --root /mnt/jujin/objects --dry-run

java -cp <cloud-classpath> com.jujin.agent.cloud.CloudObjectFileImportApp \
  --root /mnt/jujin/objects
```

行为：

- 默认跳过 `cloud_object` 中已存在的 key，避免旧文件覆盖较新的对象；
- `--overwrite` 才覆盖目标；
- 有 `.meta` 时校验 SHA-256，并沿用 contentType；
- 无 `.meta` 的历史对象按 `application/octet-stream` 导入；
- 超过 `agent.object.max-bytes` 的文件记为失败，不写入；
- 支持重复执行；失败项会输出路径，修复后可重跑。

导入完成并核对对象数/抽样读取后，旧文件卷可以下线；不要在此之前删除源文件。

## 运维概览

`CloudStorageStatsApp` 同时输出 live、archive 和 total：

```text
objects backend=postgres liveCount=... liveBytes=...
        archiveCount=... archiveBytes=... totalCount=... totalBytes=...
        oversized=... archiveOversized=...
```

`oversized` / `archiveOversized` 是相对**当前** `agent.object.max-bytes` 的超限对象数；
调小上限后可以先用它识别历史大对象。

`objectBuckets` 仍只展开 live 表的 bucket；归档按全局总量统计，避免运维为归档
单独跑 SQL。S3 后端不做全量对象遍历，`live/total` 输出 `-1`。

归档任务和 `restore` 也按当前上限执行：超过上限的 live 对象不会被搬进归档，
归档对象恢复时会被拒绝，不会把超大对象重新写回 live 表。
