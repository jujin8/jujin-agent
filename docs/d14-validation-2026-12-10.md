# D14 评分缓存：真实回测 A/B 与多进程压测（2026-12-10）

> 目的：验证 `ScoringSignalProvider` 的磁盘评分缓存**不改变回测结果**，并测出
> 冷/热缓存差异；同时用独立 JVM 压测同一缓存文件的原子写/读。
> 本轮只增加验证测试与本文档，未改生产缓存逻辑。

## 1. 环境与口径

- 代码基线：`9bc5d05a`（Analyst 组合化收口后）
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

## 2. 真实回测 A/B

| 运行 | 缓存状态 | runId | 耗时 | 总收益 | 交易笔数 | 日记录 | realtime fallback |
|---|---|---|---:|---:|---:|---:|---|
| 冷跑 | 空（首次计算） | `btmxhjymaf3` | **52.7s** | -21.09% | 14 | 19 | 用 |
| 第二次 | **未命中**（mtime 变化，见 §4） | `btmxhjzw004` | 58.8s | -21.09% | 14 | 19 | 用 |
| 热跑 | 3 个评分文件全部命中 | `btmxhk3fhk5` | **5.9s** | -21.09% | 14 | 19 | 否（直接复用缓存） |

热跑日志：

```text
磁盘缓存命中: 4713 只股票 @2026-06-15
磁盘缓存命中: 4714 只股票 @2026-06-29
磁盘缓存命中: 4718 只股票 @2026-07-10
Backtest done ... elapsed=5918ms 收益=-21.09%
```

对比结果：三次的 `metrics`、`records`、`trades` **逐字段相等**；
冷跑与热跑都产生 14 笔交易、19 条日记录。热跑把 52.7s 降到 5.9s（约 -89%）。

结果摘要的 SHA-256 前缀（三次一致）：`metrics=dfab615c0d582329`、
`records=716ffbe35389024a`、`trades=b2df0d4cc64a226d`。

> 说明：这组"A/B"是**空缓存冷跑 vs 命中缓存热跑**；缓存只改变评分取得路径，
> 没有改变选股/交易/收益结果。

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

## 4. 发现：mtime 指纹会在 WAL checkpoint 后误失效

第一次热跑（`btmxhjzw004`）没有命中缓存，日志显示重新评分。原因不是缓存文件损坏，
而是 `dataFingerprint()` 用 `quote.db/factor.db/reference.db` 的**文件 mtime**：

- 冷跑期间 SQLite 的 WAL 达到阈值后 checkpoint 到主库，`quote.db` 的 mtime 变化；
- 下一次回测算出的缓存版本不同，于是找不到刚写下的三个文件；
- checkpoint 完成、mtime 稳定后，第三次运行才命中（`btmxhk3fhk5`）。

影响：**正确性不受影响**（最多多算一次），但每次数据 WAL checkpoint 后会出现
一次无谓的冷跑；跨机器复制数据也会因为 mtime 不同而直接失去缓存。

后续建议（未在本轮改动）：

1. 用逻辑数据版本替代 mtime：例如 `factor.db` 的 `MAX(as_of)/MAX(computed_at)`、
   数据导入完成标记，或 SQLite change counter + WAL 状态的稳定组合；
2. 让数据采集/预计算完成后显式写一个 `data-version` 标记，缓存键只读它；
3. 补一条"checkpoint 后同内容仍命中"的回归测试。

## 5. 复现与清理

- 服务启动后跑两次相同请求即可看到冷/热差异；清空
  `<JJ_HOME>/outputs/batch/cache/*.jsonl` 可重新冷跑。
- 真实 A/B 用的临时 `JJ_HOME` 已停止服务；缓存与结果未写入仓库。
