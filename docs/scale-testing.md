# 批量导入规模测试

## Quote SQLite → PostgreSQL

默认不跑，只有设置行数才运行：

```bash
mvn -o -Dmaven.repo.local=/tmp/jujin-m2-current \
  -DskipFrontend=true \
  -pl jujin-cloud/cloud-core -am \
  -Dtest=QuoteSqliteImportScaleTest \
  -Djujin.scale.test.rows=1000000 \
  -Dsurefire.failIfNoSpecifiedTests=false \
  test
```

验证：

- SQLite bars → `cloud_bars`；
- `QuoteSqliteImporter` staging/promote；
- 最终行数等于输入行数；
- 输出耗时和 rows/sec。

示例小规模结果：

```text
SCALE quote import: rows=5000 elapsedMs=437 rowsPerSec=11441.6
```

## 37M bars 建议

不要在开发库直接跑。建议：

1. 使用独立 PostgreSQL 实例；
2. 关闭不必要日志；
3. 准备足够 WAL 空间；
4. 分批监控：
   - `cloud_data_ingest` 状态；
   - `cloud_bars` 行数；
   - PostgreSQL WAL 增长；
   - 进程 RSS；
5. 通过 `QuoteSqliteImporterApp` 或等价入口执行真实 quote.db；
6. 完成后跑行数/日期范围/checksum 校验。

## Factor archive → PostgreSQL

默认不跑，只有设置行数才运行：

```bash
mvn -o -Dmaven.repo.local=/tmp/jujin-m2-current \
  -DskipFrontend=true \
  -pl jujin-cloud/cloud-core -am \
  -Dtest=FactorArchiveScaleTest \
  -Djujin.scale.factor.rows=1000000 \
  -Dsurefire.failIfNoSpecifiedTests=false \
  test
```

验证：

- SQLite `precomputed_factors_v2` → `cloud_factor_v2`；
- factor archive manifest/大小/年份校验；
- staging → promote；
- 最终行数等于输入行数；
- 输出耗时和 rows/sec。

示例小规模结果：

```text
SCALE factor archive import: rows=5000 elapsedMs=342 rowsPerSec=14619.9
```

## Worker 崩溃接管

`WorkerLeaseTakeoverTest` 用三个独立 PostgreSQL 连接模拟：

```text
Worker A claim task
  → 不发 heartbeat，模拟崩溃
  → lease 过期
  → Worker B claim
  → attempts=2
  → Worker B heartbeat/complete
```

验证：

- lease 未过期时 B 不能抢；
- lease 过期后 B 可接管；
- attempts 递增；
- B heartbeat/complete 正常；
- 最终状态 DONE。

## local 文件对象存储并发（仅 local 版）

Cloud 不再使用共享文件卷；以下命令只针对 jujin-local 的 FileObjectStorage。默认不跑，只有设置对象数才运行：

```bash
mvn -o -Dmaven.repo.local=/tmp/jujin-m2-current \
  -DskipFrontend=true \
  -pl jujin-local/local-storage -am \
  -Dtest=FileObjectStorageConcurrencyScaleTest \
  -Djujin.scale.object.objects=10000 \
  -Djujin.scale.object.size.kb=256 \
  -Djujin.scale.object.threads=16 \
  -Dsurefire.failIfNoSpecifiedTests=false \
  test
```

验证：

- 多线程并发 put；
- 临时文件 + 原子 rename；
- 写入后对象数/总字节正确；
- 所有 `.meta` 存在且 SHA-256 可校验；
- audit healthy。

示例小规模结果：

```text
SCALE object storage: objects=128 sizeKb=64 threads=8 elapsedMs=484 mbPerSec=16.5
```

## 当前边界

已有：

- Kline/quote 导入压测入口；
- 多 Worker Kline 并发写入测试；
- durable job 并发抢占测试。

待补：

- factor archive 大规模导入压测；
- 多进程 Worker 崩溃接管；
- 对象存储大对象/并发压测。
