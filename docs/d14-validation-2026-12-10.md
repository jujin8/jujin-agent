# D14 评分缓存验证（2026-12-10）

> 结论：评分缓存键已改为**逻辑数据版本**；同内容即使经历 SQLite WAL checkpoint、
> 复制或修改 mtime 仍命中，逻辑内容变化才失效。真实回测 A/B 的结果一致。

## 1. 口径

- 代码基线：`34b5d285`（逻辑数据版本修复），本文补充 checkpoint 回归。
- local 单机版，`JJ_DATA` 指向本机真实公开数据根；`JJ_HOME` 使用临时目录
  （账户/config 从本机复制，不污染真实 home）。
- 数据：`precomputed_factors_v2` 覆盖 2025-01-02 至 2026-12-07。
- 回测：`momentum`，`2026-06-15 ~ 2026-07-10`（19 个交易日），
  `topN=10`，初始资金 1,000,000，默认费率，基准 `399006`。

```bash
curl -X POST \
  'http://127.0.0.1:18098/api/backtest/run?strategy=momentum&start=2026-06-15&end=2026-07-10&capital=1000000&topN=10'
```

## 2. 真实回测 A/B

| 运行 | 缓存状态 | runId | 耗时 | 总收益 | 交易数 | 日记录 |
|---|---|---|---:|---:|---:|---:|
| 冷跑 | 空缓存 | `btmxhkkpe41` | **67.4s** | -21.09% | 14 | 19 |
| 热跑 | 3 个评分文件全部命中 | `btmxhkm78i2` | **7.5s** | -21.09% | 14 | 19 |
| 热跑 + `touch` 数据文件 | 3 个评分文件仍全部命中 | `btmxhkmfdi3` | **8.9s** | -21.09% | 14 | 19 |

热跑日志：

```text
磁盘缓存命中: 4713 只股票 @2026-06-15
磁盘缓存命中: 4714 只股票 @2026-06-29
磁盘缓存命中: 4718 只股票 @2026-07-10
Backtest done ... elapsed=7485ms 收益=-21.09%
```

三次的 `metrics`、`records`、`trades` 逐字段相等；结果摘要哈希一致：
`metrics=dfab615c0d582329`、`records=716ffbe35389024a`、`trades=b2df0d4cc64a226d`。

冷跑包含首次因子统计查询；热跑约 7–9 秒，修复后的**第一次重复运行**即可命中。

## 3. 回归测试

- `jujin-local/local-app/.../D14CheckpointCacheTest#checkpointKeepsSameLogicalVersionAndCacheHit`
  - 写入真实 SQLite WAL；
  - 生成评分缓存；
  - 执行 `PRAGMA wal_checkpoint(TRUNCATE)`，再修改主库 mtime；
  - 断言逻辑版本不变且缓存仍命中。
- `ScoringSignalProviderCacheTest#sameLogicalContentHitsAfterMtimeChanges`
  - 只改数据文件 mtime，第二个 provider 仍命中。
- `ScoringSignalProviderCacheTest#logicalVersionChangeInvalidatesCache`
  - 逻辑版本变化必须换 key，不能复用旧评分。
- `FactorCompactStoreTest#dataVersionTracksLogicalRowsNotMtime`
  - local 逻辑版本随因子写入变化，仅 mtime 变化不变。
- `PostgresFactorStoreTest`
  - legacy/active 因子写入后逻辑版本变化。

## 4. 多进程压测

- 4 个独立 JVM；
- 每进程 100 轮 `saveToDisk` + `loadFromDisk`；
- 每轮 500 条评分，同一日期/策略/版本；
- 读者只能看到完整 500 条或无文件，不能看到半截 JSONL；
- 结束后最终文件完整、无 `.tmp`。

```bash
bash scripts/check-d14-cache.sh
```

结果：**1 test passed**。

## 5. 缓存键实现

```text
cacheVersion = v4
             + 策略权重哈希
             + FactorStorePort.DATA_VERSION
             + logicalDataVersion
             + sectorSignature
```

- local `PrecomputedFactorStore.dataVersion()`：因子/技术指标（v2 与旧 JSON）行数 +
  最新 as-of + `MAX(computed_at)` + 归档行数。
- cloud `PostgresFactorStore.dataVersion()`：active ingestId/dataVersion；
  无 active 时回退 legacy 表统计。
- 不再读取 `quote.db/factor.db/reference.db` 的文件 mtime。

## 6. 复现与清理

```bash
# 冷跑后重复同一请求，应看到磁盘缓存命中
# 清空 <JJ_HOME>/outputs/batch/cache/*.jsonl 可重新冷跑
# D14 多进程压测
bash scripts/check-d14-cache.sh
```

真实 A/B 使用的临时 `JJ_HOME` 已停止并清理；结果与缓存未写入仓库。
