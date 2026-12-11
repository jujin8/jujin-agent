# 批量导入规模测试

## 2026-12-11 实测结果

本轮在本机 PostgreSQL `jujin8` + 临时 schema 上真实运行，测试结束后 schema 已清理：

| 场景 | 参数 | 测试耗时 | 吞吐 / 结果 |
|---|---|---:|---|
| Factor archive import | 1,000,000 行 | 43.42s | 37.579s 导入，26,610.6 rows/s；行数校验通过 |
| Quote SQLite import | 100,000 行 | 2.382s | 1.470s 导入，68,027.2 rows/s；行数校验通过 |
| File object storage 并发 | 10,000 × 256KB，8 线程 | 44.82s | 38.424s 写入，65.1 MB/s；`audit healthy` |
| Worker lease takeover | 租约过期接管 | 1.690s | 同 JVM 三连接模拟（`WorkerLeaseTakeoverTest`） |
| Worker 进程崩溃接管 | 独立 JVM + lease 2s | 4.878s | `WorkerProcessTakeoverTest` 通过：子进程 halt 崩溃，另一子进程接管，attempts=2，最终 DONE |

结论：

- factor archive 与对象存储两项原“待补”压测已跑通；
- 多进程 Worker 崩溃接管已用独立 JVM 跑通（真实子进程 `halt(0)`，非连接模拟）；
- quote 100k 结果只作为导入吞吐参考，不代表 37M 全量生产耗时。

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

### 跨 JVM（真实进程崩溃）

`WorkerProcessTakeoverTest` 启动两个独立 Java 子进程（`WorkerProcessMain`），共享父测试的
PostgreSQL schema：

```text
Worker A（子 JVM）claim task（lease 2s）
  → 不发 heartbeat，Runtime.halt(0) 模拟崩溃
  → 父进程等租约过期
  → Worker B（子 JVM）claim
  → attempts=2
  → Worker B heartbeat/complete
```

覆盖：真实子进程崩溃（连接池未关闭、无清理）、父进程通过 `surefire.test.class.path`
拼 classpath、子进程设置 `CloudPostgresConfig` 系统属性直连同一 schema、子进程超时清理。

```bash
JJ_TEST_POSTGRES_URL=jdbc:postgresql://127.0.0.1:5432/jujin8 \
JJ_TEST_POSTGRES_USERNAME=dzb JJ_TEST_POSTGRES_PASSWORD=root \
mvn -o -B -ntp -DskipFrontend=true -pl jujin-cloud/cloud-core -am \
  -Dtest=WorkerProcessTakeoverTest -Dsurefire.failIfNoSpecifiedTests=false test
```

2026-12-11 实跑：`Tests run: 1, Failures: 0, Errors: 0`，耗时 4.878s；结束后临时 schema
已清理、无残留 Worker 子进程。

### 同 JVM 多连接（快速回归）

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

已补（2026-12-11）：

- factor archive 大规模导入压测（1M 行）；
- 对象存储大对象/并发压测（10k × 256KB）；
- **多进程 Worker 崩溃接管**：`WorkerProcessTakeoverTest` 用独立 JVM 真实 `halt(0)`
  崩溃并完成接管（attempts=2、最终 DONE），不再只是 DB 连接模拟。

仍待补：

- 多进程接管只覆盖单 Worker 场景；多副本并发抢同一批任务的吞吐/公平性未压测。
