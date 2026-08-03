# 存储架构 v2 — 多库拆分 + 按日打包快照

> 2026-08-02 | 目标：回测热路径性能 + 预计算写入放大治理

## 设计动机（实测数据）

| 问题 | 证据 |
|---|---|
| 逐行 H2 表写入放大 | `stock_daily_meta` 6.87M 行，MVStore 增量写入实测 2.3GB → 13GB 仍未完成 |
| 单日全市场查询慢 | 从 2.3GB 因子库读当日 5093 行 ≈ 89ms/天（页面分散） |
| 因子 CLOB 解析不是瓶颈 | 单日 5089 行 query=340ms、query+parse=355ms（解析仅占 ~3%） |
| 回测热路径读 K 线文件 | 成交路径 volume/high/low 每笔 ~100µs，量小但零散 |

结论：**不逐行搬 K 线，不拆 JSON 成列**；把"一个交易日的全市场快照"整体打包成
一个 BLOB，行数从 687 万降到 ~1543。

## 目标拓扑（3 个 H2 文件，各自独立连接池）

```
store/fundamentals.mv.db   L1 基本面 fin_data（不变）
store/precomputed.mv.db    precomputed_factors + tech_indicators
                           （stock_daily_meta / market_context 降级为只读回退，不再写入）
store/market.mv.db  (NEW)  daily_chunk（按交易日打包）+ market_context（迁移）
```

Freeway 多库机制：`DatabaseHub` + `binder.contribute(NamedDatabase.class)`，
每库一个 `PoolConfig`/连接池/页面缓存，互不污染；compact 可独立执行。
AppModule 已注册 `precomputed` 与 `market`。

## daily_chunk 格式

- 每交易日一行：`(as_of PK, row_count, payload VARBINARY)`
- payload = 全市场打包：header(8B) + N×55B 行 + CRC32
- 行 = code(6B) + flags(1B: ST/可交易/流动性) + close/open/high/low/amount(double×5) + volume(int64)
- 1543 交易日 × ~300KB ≈ 389MB（旧逐行库 2.3GB，**6× 缩小**）
- 单日读取实测：16ms 冷 / 2-4ms 热（旧路径 89ms）

## 回测热路径

`KlineMarketDataAccess` 三级数据源：

1. **market 库 chunk**（主）：snapshot/价格/停牌/成交/涨跌停区间全部来自当日解码
2. **precomputed 库 stock_daily_meta**（回退）：未迁移的历史日期
3. **K 线文件**（最终兜底）：两者皆无

预计算写入：`computeStock` 已持有全量 K 线 → 顺带产出快照行（零额外 IO），
writer 按日期聚合并整日 MERGE。market_context 写入 market 库。

## 其他同步优化

- **评分磁盘缓存上线**（原为死代码）：BacktestRun 注入 appDir 并启用；
  文件名带因子集合版本 `scores-{date}-v{hash}.jsonl`，跨策略复用（加载后按当前策略分重排）
- **缺失因子永久记忆**：实时补算后仍 0 命中 → 本回测内跳过（FLOW/打板等无源因子）
- **基本面缓存跨刷新复用**：key = code|yyyy-MM（发布滞后 90 天，月内不变）

## 迁移

```bash
# 后端停止后执行（幂等，可重跑）
mvn -pl jujin-agent-app exec:java \
  -Dexec.mainClass=com.jujin.agent.migration.MarketDailyMigrator

# 测试/离线环境可覆盖 URL：
java -Dmigrate.oldUrl=... -Dmigrate.marketUrl=... \
  -cp ... com.jujin.agent.migration.MarketDailyMigrator <appDir>
```

实测全量 6.87M 行迁移 ≈ 13 秒（tmpfs 副本，无 K 线读取）；
真实环境含 K 线文件读取，预计 2-6 分钟。迁移后旧表保留作为回退，
新预计算不再写入旧表。

## 回测耗时预期

| 环节 | 优化前（4 年动量估算） | 优化后 |
|---|---:|---:|
| 每日快照 1100 天 × 89ms | ~98s | ~3-5s |
| 评分刷新（磁盘缓存首次后） | 每次 1.5-3s × 110 | 首次后 ~50ms/次 |
| 缺失因子补算 | 每刷新 ~8s（FLOW/打板） | 首次后 0 |
| 基准/价格点查 | 每日 2 次 H2 | 内存命中 |
