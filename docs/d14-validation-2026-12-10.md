# D14 评分缓存：真实回测 A/B 与多进程压测（2026-12-10）

> 目的：验证 `ScoringSignalProvider` 的磁盘评分缓存**不改变回测结果**，并测出
> 冷/热缓存差异；同时用独立 JVM 压测同一缓存文件的原子写/读。
> 本轮同时把 D14 的缓存键从文件 mtime 改为**逻辑数据版本**，并补上
> “同内容、仅 mtime 变化仍命中”的回归测试。

## 1. 环境与口径

- 代码基线：`9bc5d05a` + D14 逻辑数据版本修复（本报告对应工作树）
- local 单机版，`JJ_DATA=/Users/dzb/Projects/jujin-agent-data/data`，
  `JJ_HOME` 使用临时目录（账户/config 从本机复制，不污染真实 home）。
- 数据：`precomputed_factors_v2` 覆盖 2025-01-02 至 2026-12-07；
  本次窗口 `2026-06-15` 至 `2026-07-10`，19 个交易日。
- 回测：`momentum`，`topN=10`，初始资金 1,000,000，费率/基准用服务默认
  （基准 `399006`）；请求：

```bash
curl -X POST \
  'http://127.0.0.1:18098/api/backtest/run?strategy=momentum&start=2026-06-15&end=2026-07-10&capital=1000000&topN=10'
```

## 2. 真实回测 A/B（逻辑数据版本）

| 运行 | 缓存状态 | runId | 耗时 | 总收益 | 交易笔数 | 日记录 |
|---|---|---|---:|---:|---:|---:|
| 冷跑 | 空（首次计算） | `btmxhkkpe41` | **67.4s** | -21.09% | 14 | 19 |
| 热跑 | 3 个评分文件全部命中 | `btmxhkm78i2` | **7.5s** | -21.09% | 14 | 19 |
| 热跑（touch 数据文件后） | 3 个评分文件仍全部命中 | `btmxhkmfdi3` | **8.9s** | -21.09% | 14 | 19 |

热跑日志：

```text
磁盘缓存命中: 4713 只股票 @2026-06-15
磁盘缓存命中: 4714 只股票 @2026-06-29
磁盘缓存命中: 4718 只股票 @2026-07-10
Backtest done ... elapsed=7485ms 收益=-21.09%
```

第三轮在运行前执行了 `touch quote.db factor.db reference.db`；文件 mtime 改变后
仍然命中，证明缓存键不再依赖 mtime。

三次的 `metrics`、`records`、`trades` **逐字段相等**；都产生 14 笔交易、19 条日记录。
结果摘要哈希（三次一致）：`metrics=dfab615c0d582329`、
`records=716ffbe35389024a`、`trades=b2df0d4cc64a226d`。

> 冷跑从修复前的 52.7s 变为 67.4s，包含首次 `dataVersion()` 的因子统计查询；
> 热跑仍约 7–9s，修复后的第一次重复运行即可命中（修复前需要等 checkpoint 后）。

## 3. 多进程压测

新增（默认只在手动环境变量下运行）：

- `jujin-engine/engine-quant/src/test/java/com/jujin/agent/quant/backtest/D14CacheStressMain.java`
- `jujin-engine/engine-quant/src/test/java/com/jujin/agent/quant/backtest/ScoringSignalProviderCacheMultiProcessTest.java`

压测内容：

- 4 个独立 JVM；
- 每个进程 100 轮 `saveToDisk` + `loadFromDisk`；
- 每轮 500 条 `StockScore`（同一日期、同一策略、同一缓存版本）；
- 读者只允许看到"完整 500 条"或"无文件/空"；结束时最终文件必须 500 条唯一股票，
  且 `outputs/batch/cache` 不残留 `.tmp`。

执行：

```bash
D14_STRESS=true mvn -o -pl jujin-engine/engine-quant -am \
  -DskipFrontend=true \
  -Dtest=ScoringSignalProviderCacheMultiProcessTest \
  -Dsurefire.failIfNoSpecifiedTests=false test
```

结果：**1 test passed**（4 进程并发写/读，无半截 JSONL、无临时文件残留）。

## 4. 修复：逻辑数据版本

- `FactorStorePort` 新增 `dataVersion()`：默认返回语义版本，生产实现覆盖。
- local `PrecomputedFactorStore`：用 `precomputed_factors(_v2)` / `tech_indicators(_v2)`
  的**行数 + 最新 as-of + MAX(computed_at)**，再加归档行数；读取不改变数据。
- cloud `PostgresFactorStore`：用 `cloud_data_version` 的 active ingestId/dataVersion，
  归档数据集也纳入。
- `ScoringSignalProvider` 的缓存键改为 `逻辑数据版本 + 板块签名`，缓存格式升到 `v4`；
  不再读 `quote.db/factor.db/reference.db` 的 mtime。

回归测试：

- `ScoringSignalProviderCacheTest#sameLogicalContentHitsAfterMtimeChanges`：
  写入缓存后只改数据文件 mtime，第二个 provider 仍必须命中；
- `ScoringSignalProviderCacheTest#logicalVersionChangeInvalidatesCache`：
  逻辑版本变化必须换 key、不能复用旧评分；
- `FactorCompactStoreTest#dataVersionTracksLogicalRowsNotMtime`：
  local 逻辑版本随写入变化，仅改 mtime 不变。

修复前现象（历史记录）：最初实现读公开库 mtime，SQLite WAL checkpoint 会改变
`quote.db` 的 mtime，导致冷跑后的第一次热跑未命中（52.7s → 58.8s）；当时正确性不受影响。
现在已由上面的逻辑版本取代。

## 5. 复现与清理

- 服务启动后跑两次相同请求即可看到冷/热差异；清空
  `<JJ_HOME>/outputs/batch/cache/*.jsonl` 可重新冷跑。
- 第三轮前执行 `touch` 数据文件可复现“同内容仍命中”。
- 真实 A/B 用的临时 `JJ_HOME` 已停止服务；缓存与结果未写入仓库。
