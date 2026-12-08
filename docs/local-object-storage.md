# 本地文件对象存储（仅 local 版）

> **Cloud 不再支持本地文件卷。** jujin-cloud 的对象存储只有两种：
> S3/OSS，或 PostgreSQL `cloud_object`；`agent.object.root` 不再是 cloud 配置。
> 以下内容仅描述 jujin-local 使用的 `FileObjectStorage`。

## local 版配置

local 版由 local storage 模块创建 `FileObjectStorage`，不需要 cloud 的
`agent.object.root` 配置。

要求：

- 所有 Cloud HTTP / Worker 副本挂载**同一路径**；
- 卷必须是持久化、可备份的；
- 推荐 NFSv4 / EFS / CephFS / 云盘等多副本共享文件系统；
- 不可以使用 emptyDir、容器临时盘或每副本独立本地盘；
- 文件系统需要支持 close-to-open 一致性和原子 rename。

local 版使用本地/共享卷；Cloud 版不使用此文件后端。

## 存储布局

```text
<root>/
  reports/...
  accounts/<accountId>/inbox/...
  docs/...
  .meta/
    reports/....meta
```

对象 key 保持逻辑路径，不进入数据库；`.meta` 不参与 `list`。

## 写路径

```text
bytes
  → 同目录临时文件
  → FileChannel.force(true)
  → 原子 move
  → 写 .meta（SHA-256 / size / contentType）
```

读取时：

```text
读取对象
  → 若存在 .meta，校验 SHA-256
  → 不匹配抛 IOException
```

所以磁盘坏块、人工覆盖、部分上传不会被静默当成正常对象。

## 安全

`FileObjectStorage` 拒绝：

- 非法 bucket；
- key 包含 `..`；
- 绝对路径；
- 反斜杠；
- 路径越界；
- NUL 字符。

## 完整性审计

```bash
java -cp ... com.jujin.agent.local.storage.object.ObjectStorageAuditApp   --root /mnt/jujin/objects
```

或使用：

```bash
mvn -pl jujin-local/local-storage exec:java \
  -Dexec.mainClass=com.jujin.agent.local.storage.object.ObjectStorageAuditApp \
  -Dexec.args="--root /mnt/jujin/objects"
```

审计项：

- 对象总数/总字节数；
- 缺失 `.meta` 的旧对象；
- SHA-256 校验失败；
- 孤儿 `.meta`；
- 失败详情（最多 100 条）。

健康对象返回 `healthy=true`；有 corruption/orphan 时命令退出码为 2。

## 备份与恢复

备份必须包含：

```text
对象文件
+ .meta 校验目录
```

建议：

```bash
rsync -a --delete /mnt/jujin/objects/ /backup/jujin-objects/
```

同时定期做 restore 演练和 SHA-256 抽样校验。

## 容量统计

`CloudStorageStats` 仅统计 Cloud 的 S3/PostgreSQL 对象；文件统计属于 local 工具：

```text
objectBackend=filesystem
objectCount / objectBytes
objectCorrupt
objectMissingMetadata
objectOrphanMetadata
```

未配置文件模式时仍统计 PostgreSQL `cloud_object`。

## 回收站与配额

默认删除是软删除：

```text
<root>/.trash/<bucket>/<key>/<timestamp>-<uuid>.obj
<root>/.trash/<bucket>/<key>/<timestamp>-<uuid>.obj.meta
```

查看回收站：

```bash
mvn -pl jujin-local/local-storage exec:java \
  -Dexec.mainClass=com.jujin.agent.local.storage.object.ObjectStorageRestoreApp \
  -Dexec.args="--root /mnt/jujin/objects --list"
```

恢复某项：

```bash
ObjectStorageRestoreApp --root /mnt/jujin/objects   --restore "reports|agent-2026-12-03-a.md|<id>"
```

目标 key 已存在时拒绝覆盖。

回收站清理：

```bash
mvn -pl jujin-local/local-storage exec:java \
  -Dexec.mainClass=com.jujin.agent.local.storage.object.ObjectStorageTrashApp \
  -Dexec.args="--root /mnt/jujin/objects --older-than-days 30"
```

单对象大小上限：

```bash
-Dagent.object.max-bytes=67108864
```

bucket 总容量软上限：

```bash
# 全局兜底
-Dagent.object.max-bucket-bytes=10737418240

# 已知 bucket 独立覆盖
-Dagent.object.max-bucket-bytes.accounts=5368709120
-Dagent.object.max-bucket-bytes.runs=2147483648
-Dagent.object.max-bucket-bytes.backtest-results=2147483648
-Dagent.object.max-bucket-bytes.batch-scores=1073741824
```

独立配置优先，未配置的 bucket 使用全局上限；全部未设置或 `0` 表示不限制。
超限 `put`/`putStream` 直接失败。

> bucket 配额是单进程写前的 best-effort 保护；多副本共享卷下不保证严格全局原子，
> 生产仍应配合卷容量告警。

阈值检查：

```bash
mvn -pl jujin-local/local-storage exec:java \
  -Dexec.mainClass=com.jujin.agent.local.storage.object.ObjectStorageCapacityApp \
  -Dexec.args="--root /mnt/jujin/objects --max-bucket-bytes 10737418240   --bucket-limit accounts=5368709120   --warn-percent 80 --critical-percent 95"
```

退出码：

```text
0 = 正常
1 = 有 bucket 达到 warning 阈值
2 = 有 bucket 达到 critical 阈值
```

## 流式读写

`ObjectStoragePort` 新增：

```java
Optional<InputStream> getStream(bucket, key)
void putStream(bucket, key, InputStream data, long sizeHint, String contentType)
```

`FileObjectStorage` 的文件模式直接边读边写临时文件，fsync 后原子替换，
不需要把整个对象先读进 `byte[]`。`PostgresObjectStorage` 仍使用默认的 byte[]
回退实现。

## 限制

当前 `ObjectStoragePort` 是 `byte[]` 接口，适合中小对象（报告、投喂文件、导出物），
不适合把超大二进制流直接塞进内存。

后续若要长期承载 GB 级对象，应增加：

```text
streamPut / streamGet
multipart upload
range request
presigned URL
对象生命周期/配额
```

## S3/OSS 替换

Cloud 的 S3 adapter 已实现；local 文件后端仅保留在 local 版，
上层 `DocumentStore` / `ReportStore` / `InboxStore` / 回测结果仓储不需要改。
