# Changelog — 架构演进轮次

> 最后更新: 2026-08-13 | jujin-agent v0.0.15

---

## v0.0.15 — 数据层确定性 + 相对强度因子 + 回测可复现性

### 因子与策略
- **REL_MOMENTUM 相对强度因子**: 个股120日收益 − 市场(000905)120日收益，momentum 策略换用（MOMENTUM→REL_MOMENTUM 0.31）——消除绝对动量虚高与逆势追高，**momentum 回测 -0.9% → +34.5%**
- **SectorHeatService 快照冻结**: 预计算期间锁定板块快照，批次内因子严格确定
- **评分缓存指纹失效**: 板块快照/新闻/资金流变化 → 评分缓存自动失效（SHA-256 指纹入文件名）；`loadFromDisk` 精确版本匹配（修复 prefix 匹配导致版本失效机制失效的缺陷）
- **FactorIcAudit 单因子 IC 审计工具**: 19 截面逐因子分层收益（top10%−bottom10% 未来20日），ROADMAP IC 最优（+0.0073）
- 动量策略过热/转弱/横盘闸门机制（实验验证后默认关闭，entryGate(ctx) 保留）

### 数据层正确性/性能
- **KlineStore 写路径重构**: 尾部追加（O(new)）+ 每文件双锁（JVM+FileChannel）+ 拒绝覆盖未知格式
- **LocalDataStore K线新鲜度** 用 latestDate 判定（日3/周10/月45天；回测模式只验覆盖度防未来数据泄漏）
- **DataFeed.collect** 并行等待 + 统一 35s deadline + 超时取消虚拟线程；`Mode` 枚举语义收敛（MERGE/FIRST_HIT）
- **TopicCache SPI 注册化**（取代 LocalDataStore 手工 switch 分发）；daily_chunk **SnapshotMatrix 并行数组** + 回测预热
- searchCache 风格 TTL 生效（momentum 10/quant 8/garp 20/value 30min）；liveCache 短 TTL（回测禁用）
- TopicNormalizer 源过滤 + 周/月K线 label + 多源一致性日志；JsonlCacheBase 大小滚动

### HTTP 统一
- **HttpExecutor**: 读超时补丁 + 按源令牌桶限流 + 指数退避重试 + 状态码重试；SourceRules 按源配置（gtimg/sinajs/eastmoney/yahoo/tickflow）
- 12 个 client 迁移统一执行器；WebhookClient/DefaultHttpGateway 收敛；`http.connectTimeoutSec` 配置键移除（连接池由 DataUtils.HTTP 接管）

### 回测与修复
- **预计算锁残留修复**: `precomputeIncremental` 嵌套调用必抛 + 无 finally 复位 → `precomputeAllStockFactorsInternal` 拆分 + `releaseRunningLock` 统一释放
- **基准指数重采**: IndexKlineReimport 全量 6 指数到 index 子目录（根目录损坏文件备份 .legacy.bak）+ KlineMarketDataAccess 根目录回退——修复 benchmarkNav 恒 1.0 缺陷
- 版本升级: **freeway 1.3.7 → 1.3.8**（ErrorHandler 替代 ExceptionMapper，H2 30s 断流修复）；**H2 2.3.232 → 2.4.240**；版本 **0.0.13 → 0.0.15**

### 回测基线（2025-01 → 2026-08，修复后）
aigu +108.4%（超额+65.4pp）| momentum +34.5% | garp +18.5% | value +13.5%——同一因子表多次回测结果严格一致

---

## v0.0.13 — 预计算多库 + DAG 扩展 + aigu 策略

### 存储/回测
- **多 H2 库拆分**: `store/precomputed.mv.db`（precomputed_factors + tech_indicators）+ 新增 `store/market.mv.db`（daily_chunk 按日打包快照，回测热路径主源）
- `stock_daily_meta` / `market_context` 降级为只读回退，不再写入（迁移工具 `MarketDailyMigrator`）
- 预计算服务 `FactorPrecomputeService`：全市场 49 因子 + 技术指标，按日切片（~5500 只虚拟线程并发）
- 回测评分磁盘缓存上线（`scores-{date}-v{hash}.jsonl`，跨策略复用）

### 诊断引擎
- DAG 扩展至 **39 节点**（light 21 / full 39；medium 32 保留在图定义中）
- PM 决策升级为 **5 档**: BUY/OVERWEIGHT/HOLD/UNDERWEIGHT/SELL
- 分析师失败重试: AnalystFundamentals 3 次、其余 2 次

### 数据层
- 基本面存储迁入 H2: `store/fundamentals.mv.db` → `fin_data` 表（`FinDataStore`，取代旧逐股 JSONL 缓存）
- 新增适配器: `TickFlowKLineAdapter`（分笔聚合）、`VolumePriceFundFlowAdapter`（量价推算）、`DabanAdapter`（打板/涨停数据）
- `XueqiuSentimentAdapter` 移除（雪球公开 API 永久关闭）

### 策略/CLI
- 新增 **aigu（艾古）策略**（AiguStrategy + AiguStrategyDef），共 4 种策略
- CLI 新增 pc-* 预计算系列（pc-factor/pc-tech/pc-ready/pc-status/pc-reset）、score、scheduler 等子命令（共 39 个）

---

## v0.0.12 — 目录重构 + 文档中文化 + 版本规范

### 目录重构
- **五层生命周期分层**替代旧平铺布局：`config.json`(根)/`market/`/`store/`/`runtime/`/`outputs/`/`logs/`
- `cache/` → `market/`，`state/` + `config/` → `store/`，`db/` → `store/`（H2 并入），`run/` → `runtime/`
- 新增 `outputs/`（回测结果/批量评分/推荐）、`runtime/`（checkpoint/backfill/pid）
- `log/` → `logs/`，`config.json` 从 `config/config.json` 升至根目录
- **26 个文件**路径常量全部更新，`STORAGE.md` 全量重写（含分层说明 + 生命周期表 + 加载矩阵）

### 文档
- **全部 21 份文档统一中文**（CLAUDE.md、README.md、PIPELINE_PATTERNS.md 等全量翻译）
- **全量过时引用修复**：`freeway-agent` → `jujin-agent`，版本号 → v0.0.12，`config/config.json` → `config.json`
- CHANGELOG 新增 v0.0.11/v0.0.12 条目
- HANDOFF.md 全量重写

### 回测日志
- 统一回测日志器，每趟独立文件 `backtest-{strategy}-{timestamp}.log`
- BacktestEngine 完整建仓交易流程日志（启动头/每日明细/完成总结）

---

## v0.0.11 — 数据管线 + 回测日志 + 因子审计

### 数据采集管线
- **全市场采集**: `DataCollector` 从 watchlist-only 扩展到全市场三层体系
  - `collectWatchlist()` / `collectWatchlistIfStale(1)` — 自选股
  - `collectAll()` / `collectAllIfStale(1)` — 全市场 ~5500 只
- **限流**: 每只 200ms sleep 避免 API 封禁
- **调度**: 每日 15:30 自动全市场增量采集（skip fresh，只采陈旧）
- **进度日志**: 每 500 只输出进度条
- **ST 过滤**: `BatchScoreEngine` 自动跳过 ST/\*ST/退市股

### 回测日志
- 统一回测日志器 `com.jujin.agent.backtest`
- 每轮回测独立日志文件: `backtest-{strategy}-{timestamp}.log`
- `BacktestEngine` 输出完整建仓交易流程:
  - 启动头: 策略名、初始资金、基准、费率
  - 每日有交易时明细行 (NAV/现金/持仓)
  - 完成总结: 总收益/年化/Alpha/夏普/卡玛/最大回撤/胜率

### 因子审计
- 全链路前瞻偏差审计通过: K线截断、基本面 90 天延迟、技术指标滑动窗口均为 asOf 时点隔离

### 基础设施 (Session #1-2)
- 项目改名 freeway-agent → jujin-agent
- H2 数据库迁移 `~/.freeway-agent/` → `~/.jujin-agent/`
- 调度器 2 个新任务: `collect-all`(手动) + `collect`(15:30 全市场)
- `scheduler.log` 独立日志（`attachSchedulerHandler` 手工 attach）
- Daemon 脚本 `bin/agent.sh`

---

## v0.0.7 — 多周期月线 + DeepSeek 合规 + 管线深化

### 月线多周期
- `TechnicalSummary.computeMonthly()` + `MonthlySummary` record（趋势/MA3-MA6排列/方向共振）
- `MarketAnalyst` 消费日线+周线+月线三周期，"daily vs weekly vs monthly"

### DeepSeek API 合规
- `buildBodyFinal()` 补 `response_format: json_object`（多轮 tool-calling 终态）
- `max_tokens` 实例化：fast=4096 / deep=8192 / thinking=8192
- PM 节点引入 Thinking Mode：`thinking: {type:"enabled"} + reasoning_effort: "high"`（非 `deepseek-reasoner` 独立模型）

### Plan 结构化字段接入
- `makePlan()` 解析 entry_range/stop_loss/target/horizon/catalysts/risk_reward 存 ctx
- `buildTraderInput()` 注入精确入场区间+止损价+目标价
- PM `buildFinalDecisionInput()` 注入计划持仓周期 vs 风格要求

### Manager 多轮深化 (deepenData)
- Manager 新增 `deepenData(topic)` tool：DataSession.extend() → 严格 Freshness 重查
- Manager prompt STEP 3 Contradiction Identification

### 分析师置信度 + 矛盾识别
- 7 分析师 JSON schema 新增 `llm_confidence`(0-100)
- `NodeOutput.put/confidence()` 读写 + `AnalystReport.confidence` 字段
- Manager prompt STEP 3 显式识别分析师矛盾，`llm_conflicts` 注入 BullBearDebate

### 诊股缓存
- `DiagnosisFreshness` 变化指纹：SHA256(logic + data dates)
- `NewsCache/AnnouncementsCache/SectorCache.latestDate()`
- `DiagnosisStoreV2.findCached()`：同日+指纹匹配 → 直接返回

### KEY 审计 + 死代码清理
- 全量 KEY 读写一致性审计（40+ 键验证通过）
- 清理 14 个死常量（PLAN_*/TRADER_* 子字段 + CAT_MARKET + LLM_ROLE）
- `QUALITY_FAILURE_COUNT` 始终写入

---

## v0.0.6 — 规范审计 + 代码修复 + IoC 收敛

### Bug 修复

| # | 问题 | 修复 |
|---|------|------|
| B1 | Error key 前缀/后缀不匹配 | `BaseAnalyst`/`RiskDebate` 写 `node + "_error"`（后缀），`DiagnosisInterceptor` 读 `"error_" + node`（前缀）→ 7 分析师 + 风险辩论的 SSE 错误事件永不发射。新增 `KEY.error(node)` → `"error_" + node`，3 处改为 `ctx.put(KEY.error(…), …)` |
| B2 | `resolvePending` 投资风格静默失败 | `getPending(code)` 返回任意风格第一个 pending，`resolve()` 按 `activeStyle.id()` 查找 → 风格不匹配时 key 对不上直接 return。改为 `pending.investStyle()` |

### 架构完善

| # | 改动 | 说明 |
|---|------|------|
| A1 | PM 仓位硬约束双层防护 | Prompt 引导（LLM 指令）+ Code 安全帽（`finalDecide()` 读取 `maxPositionPct`，超限 clamp + WARN 日志） |
| A2 | 分析师层哲学独立性 | 删除 `FundamentalsAnalyst` 提示词中硬编码的 contrarian strategy 声明，恢复三层架构 |
| A3 | 反思提示注入分析师报告 | `generateReflection()` 新增 `e.reportsJson()` 传入 LLM，支持逐条验证 7 个分析师判断 |

### 命名规范化

| # | 改动 | 说明 |
|---|------|------|
| N1 | `valueContrarian` → `value` | 投资风格 canonical ID 简化，保留 `valueContrarian` 为向后兼容别名。全链路更新：后端 11 文件 + 前端 3 文件 + 文档 3 文件 |
| N2 | `StockNameIndex` → `StockInfoIndex` | 文档统一为实际类名 |

### IoC 收敛

| # | 改动 | 说明 |
|---|------|------|
| I1 | 消除 c-> lambda | `FastLlmClient`/`DeepLlmClient` 加 `@Inject` + `@Value` 构造器，`AnalysisModule` 从 `to(c -> new FastLlmClient(...))` 改为 `to(FastLlmClient.class)` |
| I2 | @Value 配置全量迁移 | `AGENT_INVEST_STYLE`（AnalyseGraph）、`LLM_API_KEY`/`LLM_BASE_URL`/`LLM_FAST_MODEL`/`LLM_DEEP_MODEL`/`LLM_BACKUP_URL`（LlmClient）全部改为 @Value 注入 |
| I3 | Config API 统一 | `DebateSummarizer`/`WebhookClient`/`InfowayClient` 的 `System.getProperty/env` 改为 `Config.isDiagnosisDebateCompress()` / `getNotifyWebhookUrl()` / `getInfowayApiKey()` |
| I4 | isLlmReady 简化 | `AnalysisModule`/`AppModule` 从 3 行 env var 检查简化为 `ConfigStore.resolveApiKey() != null` |

### 规范审计（7 份文档 vs 代码对比修正）

| 文档 | 主要修正 |
|------|---------|
| `STORAGE.md` | K线 big-endian（非 little-endian）、heap buffer（非 mmap）、V1 透明兼容（非迁移）、investStyle 字段补充、全量重写（非增量 upsert）、加载机制表扩展 |
| `ARCHITECTURE.md` | DAG 30→24 节点、QualityGate 位置（分析后非前）、新增 6 个 DAG 节点、adapter 15→19、endpoint 30+→60+ |
| `DATA_ARCH.md` | K线格式三连修正、adapter 数量、DAG 节点数、SSE 事件格式、Manager 数据访问例外、checkpoint 状态 |
| `DATA_SPEC.md` | credibility 值全量对齐、HotMoneyAnalyst SIGNALS（非 SENTIMENT）、MarketAnalyst 无 dataSpecs、fundamentals-cache 归位、K线格式 |
| `ROADMAP.md` | 多周期 K 线移到已完成、DAG 30 节点、重试范围修正、fallback 状态降级、7 项重复清理 |
| `PIPELINE_PATTERNS.md` | PM 双层约束描述、KEY.error() 方法补充、KEY 常量名更新 |
| `TODO.md` | 清理 7 项已完成重复、虚假完成修正、建议顺序精简 |

### 版本

| 变更 | 说明 |
|------|------|
| 0.0.4 → 0.0.5 | pom.xml ×3 + package.json ×2 + ROADMAP + STORAGE/DATA_ARCH/DATA_SPEC 文档版本号 |

---

---

## v0.0.1 — 初始架构 (2026-06-27)

### 设计改进 (D-series)

### 设计改进 (D-series)

| # | 改进 | 实现 |
|---|---|---|
| D1 | 共享 HttpClient | `DataUtils.HTTP` 全局复用，8+ 客户端共享连接池 |
| D2 | Token 感知 | `TokenCounter` 估算中文字符 token 数，超 64K 阈值自动截断新闻 |
| D3 | 重试机制 | `runAnalyst`/`runNewsAnalyst` 失败自动重试 1 次 |
| D4 | K线走数据库 | A股诊断从 `KLineRepository.query()` 读 K线，不再实时调百度 API |
| D5 | Watchlist 持久化 | `WatchlistStore` JSON 文件读写，`GET/POST /api/watchlist/{market}` |

### 新能力 (M-series)

| # | 能力 | 端点 |
|---|---|---|
| M1 | 回测系统 | `GET /api/backtest/{code}?from=&to=` — 历史诊断，胜率/收益率统计 |
| M2 | 多股票对比 | `GET /api/compare?codes=a,b,c` — 逐只诊断 + LLM 综合排序推荐 |
| M5 | PE 筛选器 | `PeScreener(PE<30)` 评分公式 `100 - PE×10` |
| P3 | 信号数据 | `SignalDataClient` — 龙虎榜/一致预期/概念板块 |

### 数据层整理 (前期)

| 改动 | 说明 |
|---|---|
| `StockQuote` → `GlobalQuote` 统一 | 删除死代码 StockQuote.java |
| `KLineBar` 公共接口 | 消除反射和 instanceof |
| `DataUtils` 集中常量/helper | GBK/UA/Pattern/field/bd/lng/intParam |
| `TencentQuoteClient` 三市场统一 | CN/US/HK 一个解析器 |
| `IndicatorService` 提取 | 从 GlobalQuoteModule 分离 |
| `DiagnosisMemory` Phase B | 回溯反思，cross-ticker 记忆 |
| 共享 HttpClient | `DataUtils.HTTP` |

### 管线完善 (前期)

| 改动 | 说明 |
|---|---|
| 24 节点 DAG | 7 Analysts → Quality Gate → 3 轮辩论 → Plan → Trader → 2 轮风险辩论 → PM |
| 5 档评级 | BUY/OVERWEIGHT/HOLD/UNDERWEIGHT/SELL |
| SSE 进度可视化 | 24 节点实时进度 + 摘要 + 点击展开 |
| Markdown 报告下载 | 前端生成 .md 文件，含全量分析 |
| EventBus 事件流 | `/api/events/stream` SSE 推送采集/诊股通知 |

---

## 新增 API 端点汇总

### 行情数据
| 方法 | 路径 | 说明 |
|---|---|---|
| GET | `/api/quote/{code}` | A股实时行情 |
| GET | `/api/quotes/batch?codes=a,b` | A股批量行情 |
| GET | `/api/quote/{code}/kline?days=60` | A股日K线 |
| GET | `/api/screen` | 选股信号 (MA金叉) |
| GET | `/api/us/quote/{ticker}` | 美股行情 (Sina→Tencent) |
| GET | `/api/us/watchlist` | 美股自选列表 |
| GET | `/api/us/kline/{ticker}?num=120` | 美股日K线 |
| GET | `/api/us/indicator/{ticker}/{name}` | 美股技术指标 (macd/rsi/kdj/boll/ma) |
| GET | `/api/hk/quote/{code}` | 港股行情 (Tencent→Sina) |
| GET | `/api/hk/watchlist` | 港股自选列表 |
| GET | `/api/hk/kline/{code}?range=6mo` | 港股日K线 |
| GET | `/api/hk/indicator/{code}/{name}` | 港股技术指标 |

### 诊股
| 方法 | 路径 | 说明 |
|---|---|---|
| GET | `/api/diagnosis/{code}` | A股诊股 (24 节点 DAG) |
| GET | `/api/diagnosis/{code}/stream` | A股诊股 SSE 进度流 |
| GET | `/api/us/diagnosis/{ticker}` | 美股诊股 |
| GET | `/api/us/diagnosis/{ticker}/stream` | 美股诊股 SSE |
| GET | `/api/hk/diagnosis/{code}` | 港股诊股 |
| GET | `/api/hk/diagnosis/{code}/stream` | 港股诊股 SSE |
| GET | `/api/diagnosis/health` | 诊股引擎状态 |

### 高级分析
| 方法 | 路径 | 说明 |
|---|---|---|
| GET | `/api/compare?codes=a,b,c` | 多股票对比诊断 + 排序推荐 |
| GET | `/api/backtest/{code}?from=&to=` | 历史回测 (胜率/收益率) |
| GET | `/api/watchlist/{market}` | 读取自选列表 |
| POST | `/api/watchlist/{market}?stocks=a,b` | 保存自选列表 |

### 数据管理
| 方法 | 路径 | 说明 |
|---|---|---|
| POST | `/api/data/collect` | 触发K线数据采集 |
| GET | `/api/data/stats` | 数据库统计 |

### 事件与健康
| 方法 | 路径 | 说明 |
|---|---|---|
| GET | `/api/events/stream` | SSE 事件流 (采集/诊股通知) |
| GET | `/healthz` | 健康检查 |

---

## 配置项

| 变量 | 默认值 | 说明 |
|---|---|---|
| `LLM_API_KEY` | (必填) | API 密钥 (也支持 `DEEPSEEK_API_KEY`) |
| `LLM_BASE_URL` | `https://api.deepseek.com/v1` | API 端点 |
| `LLM_FAST_MODEL` | `deepseek-v4-flash` | 快速模型 (分析师/辩论) |
| `LLM_DEEP_MODEL` | `deepseek-v4-pro` | 深度模型 (Manager/PM) |
| `DIAGNOSIS_DEBATE_ROUNDS` | `3` | 牛熊辩论轮次 |
| `DIAGNOSIS_RISK_ROUNDS` | `2` | 风险辩论轮次 |
| `MEMORY_MAX_ENTRIES` | `50` | 记忆日志最大条数 |
