# 公共数据写入面迁移

> 状态：Phase 8 已落地；default partition 迁移、per-dataset retention 已可用。
> 2026-12-05 已从 local 实际数据根
> `/Users/dzb/Projects/jujin-agent-data/data` 完成全量导入：
> bars 11,255,427；adj_factor 56,443；daily_universe 11,221,814；
> factor_v2 2,400,444；tech_v2 2,393,431；archive 2015–2024 共 17,836,062 行；
> reference 的财报/新闻/公告/估值/两融/资金流/一致预期/板块均已 active。
> 旧稀疏库产生的 ingest 已由 `CloudDataRetention` 清理。

## 结论

- 不做长期 `cloud-PG + local-SQLite` 双主写入。
- local 模式：SQLite 单写。
- cloud 模式：PostgreSQL / 对象存储单写。
- 现有 SQLite 应做一次性导入，而不是重新全量回填。
- 导入必须经过 staging + validation + atomic dataVersion promotion。

## 为什么导入

现有公开数据包含：

| 数据 | 量级 |
|---|---:|
| `quote.bars` | 约 3712 万行 / 2.3GB |
| `daily_universe` | 约 588 万行 |
| `factor.db` | 约 17.5GB |
| `reference.db` | 数十 MB |
| `news/announcements` | 约 41 万行 |

全量外部回填会受行情源限流、历史数据可得性和网络失败影响；因子重算成本也高。
因此：

```text
SQLite snapshot
  → staging
  → row/date/checksum validation
  → active dataVersion
```

## Phase 1a：reference.fin_data 导入

新增：

```text
cloud_data_ingest
cloud_data_version
cloud_fin_data
```

导入器：

```text
ReferenceFinDataImporter
```

Cloud 财报读取切到：

```text
PostgresFundamentalStore
```

## Phase 1b：reference payload / sector 导入

新增：

```text
cloud_news / cloud_announcements
cloud_valuation / cloud_margin / cloud_fundflow / cloud_consensus
cloud_sector_snapshot / cloud_sector_heat
```

读适配器：

```text
PostgresNewsStore / PostgresAnnouncementStore
PostgresValuationStore / PostgresMarginStore
PostgresFundFlowStore / PostgresConsensusStore / PostgresSectorStore
```

全量导入命令：

```bash
mvn -pl jujin-agent-cloud exec:java \
  -Dexec.mainClass=com.jujin.agent.cloud.imports.ReferenceSqliteImportApp \
  -Dexec.args="--source /path/reference.db --data-version 2026-12-01-import-1"
```

## Phase 2：quote 导入

新增：

```text
cloud_bars（按年分区 + default）
cloud_adj_factor
cloud_daily_universe
```

导入：

```text
QuoteSqliteImporter
```

命令：

```bash
mvn -pl jujin-agent-cloud exec:java \
  -Dexec.mainClass=com.jujin.agent.cloud.imports.QuoteSqliteImportApp \
  -Dexec.args="--source /path/quote.db --data-version 2026-12-02-import-1"
```

Cloud `KlineReadPort` 切到：

```text
PostgresKlineStore
```

## Phase 3：factor v2 compact 导入

新增：

```text
cloud_factor_key
cloud_factor_v2
cloud_tech_v2
```

导入：

```text
FactorSqliteImporter
```

命令：

```bash
mvn -pl jujin-agent-cloud exec:java \
  -Dexec.mainClass=com.jujin.agent.cloud.imports.FactorSqliteImportApp \
  -Dexec.args="--source /path/factor.db --data-version 2026-12-02-import-1"
```

导入前校验：

```text
app_meta.caliber:factors == amount=wan|volume=lots|v7
```

## Phase 4a：K 线在线写端口

新增：

```text
KlineWritePort
```

- local：`KlineStore`；
- cloud：`PostgresKlineWriter`，写 active bars ingest；
- `MarketBarIngestor` / `DataCollector` / `AdjustmentDriftDetector` 端口化。

## Phase 4b：复权因子写端口

新增：

```text
AdjFactorWritePort
```

- local：`AdjFactorStore`；
- cloud：`PostgresAdjFactorWriter`；
- 腾讯 K 线、复权因子重推和校验链路端口化。

## Phase 4c：新闻/公告在线写

新增：

```text
NewsWritePort
AnnouncementWritePort
```

- local：`NewsCache` / `AnnouncementsCache`；
- cloud：`PostgresNewsStore` / `PostgresAnnouncementStore`；
- 新闻/公告采集、事件回填和 replay 写 active ingest。

## Phase 4d：其余 reference 在线写

新增：

```text
ValuationWritePort / MarginWritePort
FundFlowWritePort / ConsensusWritePort / SectorWritePort
```

- local：对应 cache；
- cloud：对应 `Postgres*Store`；
- 估值/两融/资金流/一致预期/板块采集全部端口化。

## Phase 5a：ingest 生命周期清理

```text
CloudDataRetention
CloudDataRetentionApp
```

策略：

```text
每个 dataset 保留 active + 最近 N 个 ingest
```

执行：

```bash
mvn -pl jujin-agent-cloud exec:java \
  -Dexec.mainClass=com.jujin.agent.cloud.imports.CloudDataRetentionApp \
  -Dexec.args="--keep-versions 1 --dry-run"
```

`--dry-run` 只报告将删除的 ingest / 行数。确认后去掉 `--dry-run`。

## Phase 5b：factor archive 导入

```text
FactorArchiveImporter
FactorArchiveImportApp
```

执行：

```bash
mvn -pl jujin-agent-cloud exec:java \
  -Dexec.mainClass=com.jujin.agent.cloud.imports.FactorArchiveImportApp \
  -Dexec.args="--archive-dir /data/factor-archive --data-version 2026-12-02-archive-1"
```

每年一个 dataset：

```text
factor.archive.YYYY
```

`PostgresFactorStore` 按 `as_of.getYear()` 在活动版本和 archive 年度版本之间路由。

## Phase 6：bars 分区滚动

```text
CloudBarPartitionManager
```

- 在线 K 线写入前幂等创建 `cloud_bars_yYYYY`；
- default 中已有该年数据时只告警，不强迁、不阻塞写入。

## Phase 8：default partition 迁移与 per-dataset retention

新增：

```text
CloudBarPartitionMigrator
CloudBarPartitionMigratorApp
```

命令：

```bash
mvn -pl jujin-agent-cloud exec:java \
  -Dexec.mainClass=com.jujin.agent.cloud.imports.CloudBarPartitionMigratorApp \
  -Dexec.args="--dry-run"
```

确认后执行全部年份：

```bash
mvn -pl jujin-agent-cloud exec:java \
  -Dexec.mainClass=com.jujin.agent.cloud.imports.CloudBarPartitionMigratorApp
```

流程：

```text
default 年数据
  → 同结构表
  → 删除 default 年范围
  → ATTACH 为 cloud_bars_yYYYY
  → 行数校验
```

整个迁移在一个事务中；失败回滚。若年度分区已存在，则使用 `INSERT ... ON CONFLICT DO NOTHING`
后删除 default 对应范围。

`CloudDataRetention` 支持 per-dataset 覆盖：

```bash
mvn -pl jujin-agent-cloud exec:java \
  -Dexec.mainClass=com.jujin.agent.cloud.imports.CloudDataRetentionApp \
  -Dexec.args="--keep-versions 1 --keep reference.news=3 --dry-run"
```

## Phase 7：存储统计与自动 cleanup

```text
CloudStorageStats
CloudStorageStatsApp
PublicDataMaintenancePort
```

查看：

```bash
mvn -pl jujin-agent-cloud exec:java \
  -Dexec.mainClass=com.jujin.agent.cloud.imports.CloudStorageStatsApp
```

每日 `ScheduledTasks.cleanup` 通过 `PublicDataMaintenancePort` 执行：

```text
agent.cloud.ingest.keep-versions=1
```

local → no-op；cloud → `CloudDataRetention`。

## Cloud 读取闭环

- `CloudDataCoverage` 只统计 active ingest：QUOTE/FUNDAMENTAL/FACTOR/EVENT/SNAPSHOT
  分别查询对应 PG 表；
- `CloudStockCatalog` 从 active `cloud_bars` 的 distinct code 提供代码目录；
  名称暂用代码占位，等股票名录/富化表导入后再补名称；
- 这两项替换了原来的空实现，避免“数据已导入 PG，但工具仍报告 0 覆盖/无股票”。

## 股票名录与分类导入

```bash
java -cp <cloud-classpath> com.jujin.agent.cloud.imports.StockJsonlImportApp \
  --stocks ~/.jujin-agent/market/stocks.jsonl \
  --stock-info ~/.jujin-agent/market/stock_info.jsonl
```

- `stocks.jsonl` 提供 code/name/market/exchange/board/area；
- `stock_info.jsonl` 提供 industry/conceptTags；
- 两边按 code 合并写入 `cloud_stock`；
- 单独重跑任一侧不会清空另一侧已有的名称/行业/概念。
- `CloudStockCatalog` 优先读 `cloud_stock`，缺失代码回落到 active bars。

2026-12-05 已从本机数据根

```text
/Users/dzb/Projects/jujin-agent-data/data/market/
  stocks.jsonl
  stock_info.jsonl
```

导入 5225 只股票。`cloud_stock` 核对结果：

```text
stocks=5225
named=5225
with_industry=5219
with_concepts=5223
numeric_area=0
```

`600519` 的行业源数据为空，概念标签正常；`600036`、`600809` 等名称和行业已补齐。
旧版 `stocks.jsonl` 中把现价写进 `area` 的纯数字脏值已在导入时清理。

## 派生快照重建

2026-12-05 从 active `cloud_bars` + `cloud_daily_universe` 重建每日快照：

```text
cloud_snapshot       11,221,814 行
  dates              2015-01-05 → 2026-12-04
  distinct codes     5,225

cloud_market_context  2,912 行
  dates              2015-01-05 → 2026-12-04
```

`cloud_snapshot` 与 active daily_universe 行数一致；`cloud_market_context`
按交易日每年重建，使用 000905 指数 bars 和板块热度。

## 行情刷新

Cloud 行情刷新走 `CloudDataRefresh`：

```text
腾讯日线 → KlineWritePort → active PostgreSQL cloud_bars
```

- 只支持 CN 6 位代码；
- `refreshOne` 拉取近 45 天并幂等 upsert；
- `refreshAll` 遍历 `cloud_stock`/active bars 目录；
- `refreshAllIfStale` 先查 `KlineReadPort.latestDate`，已足够新的标的跳过；
- 源台账暴露 `tencent-kline`，写入市场为 CN。

实机验证：600519/600036/600809 各刷新 33 根，最新日期 2026-12-04。

## 派生数据运维重建

行情刷新会自动重建派生表；如需不刷新行情、单独重建指定区间：

```bash
java -cp <cloud-classpath> com.jujin.agent.cloud.imports.CloudDerivedRebuildApp \
  --from 2026-11-01 --to 2026-12-04
```

命令只接受显式日期区间，按 active bars/universe 重算：

```text
cloud_snapshot
cloud_market_context
```

## 数据集审计

```bash
mvn -pl jujin-agent-cloud exec:java \
  -Dexec.mainClass=com.jujin.agent.cloud.imports.CloudDataAuditApp
```

只读输出每个 dataset 的 active ingest、dataVersion 和 ingest 状态分布。
空源表应显示 `SKIPPED`；失败才显示 `FAILED`。

`cloud_data_version.active_ingest_id` 已有外键指向 `cloud_data_ingest`（V36），
active 指针不能再指向不存在的 ingest。

## 禁止事项

- 业务事务中同时写 SQLite 和 PG；
- 多个 Cloud API 副本各写自己的 SQLite；
- 在 LIVE SQLite 上直接导入而不做一致性快照；
- 未校验 active version 就覆盖 reader 正在读的数据。

## Fundamentals 在线写

`EastMoneyFundamentalsAdapter` / `InfowayFundamentalsAdapter`
通过 `FundamentalStorePort` 写入；Local 落 `FinDataStore`，Cloud 落
`PostgresFundamentalStore` 的 active ingest。

## 并发管线验证

`CloudPipelineConcurrencyTest` 使用独立 `CloudDatabase` 连接模拟两个 Worker：

- 同时首次写 Kline，断言只有一个 live ingest、行数正确；
- 同时抢一个 durable job，断言只有一个领取者。
