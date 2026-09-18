# CLAUDE.md

本项目工作指南。

## 前置指令

> **Freeway 框架**: 自研 IoC/HTTP/Boot 框架，不是 Spring。源码在 `../freeway-2`（与本项目同级目录；发布坐标 `com.jujin8.freeway:*:1.5.3-SNAPSHOT`）。
> 1. 只改 jujin-agent，不动 freeway 框架。框架能力通过版本升级获取。
> 2. 优先使用 Freeway 原生机制（freeway-logging.properties、Route、RuntimeHook），不要绕过框架手动造 handler/route。
> 3. Freeway snapshot 从 Central Snapshots 拉：`https://central.sonatype.com/repository/maven-snapshots/`
> 4. 实现前先读 freeway 的测试用例——测试代码就是 API 文档。
> 5. 代码审查要验证计算逻辑，不只眼看表面命名。

## 构建与运行

```bash
mvn -pl jujin-agent-app exec:java -Dexec.mainClass=com.jujin.agent.app.AgentApp  # 启动后端
mvn -pl jujin-agent-app package -DskipTests && java -jar target/jujin-agent.jar   # uber-jar
mvn -pl jujin-agent-cli package -DskipTests
java -jar jujin-agent-cli/target/jujin-agent-cli-*.jar diag 600519              # CLI
cd jujin-agent-frontend && npm install && npm run dev                                # 前端 :3000，/api → :8080
mvn test                                                                             # 全部测试
mvn -pl jujin-agent-app test -Dtest=XxxTest                                          # 单项测试
```

**运维脚本**（`bin/`）：`jujin-agent.sh`/`.bat` 生产 uber-jar 启停（build/rebuild/start [port]/stop/restart/status/log）、`backend.sh` 开发模式后端、`backtest.sh` 回测运行器、`precompute.sh` 历史因子重算、`topscore.sh` 今日评分 TOP10、`fa.sh`/`fa.bat` CLI 启动器（target jar 优先 + 端口健康回退 8080）。

**测试**: 真集成测试（实盘 API，无 mock/stub）。路径 `src/test/java/com/jujin/agent/{data,app,profile}/`。

**日志**: SLF4J → JUL（java.util.logging），由 `jujin-agent-app/src/main/resources/freeway-logging.properties` 统一配置（root INFO; `com.jujin.freeway`=WARNING; `com.jujin.agent`=INFO）。JUL 级别名——DEBUG=FINE。文件日志（含轮转）由 Freeway 原生接管，详见 `docs/configuration.md`。

## 必需配置

```bash
# LLM（可选，设任意一个）
LLM_API_KEY | DEEPSEEK_API_KEY  # 诊断必需
LLM_BASE_URL                     # 默认 https://api.deepseek.com/v1
LLM_FAST_MODEL | LLM_DEEP_MODEL  # 默认 deepseek-v4-flash / deepseek-v4-pro
LLM_BACKUP_URL                   # 可选故障转移网关
NOTIFY_WEBHOOK_URL               # 企业微信通知
INFOWAY_API_KEY                  # 可选增强数据
DIAGNOSIS_DEBATE_ROUNDS=3        # 多空辩论轮数
DIAGNOSIS_RISK_ROUNDS=2          # 风险辩论轮数
```

**配置提供者 = 应用入口。** `AgentConfigLoader`（`app/AgentConfigLoader.java`，在 `AgentApp.main` 中通过 `.config(...)` 注入）是唯一配置来源：生成完整 `AppConfig`——合并 `~/.jujin-agent/config.json`（嵌套键扁平化 + UPPER_SNAKE 别名）、框架级联（application.* → profiles → `FREEWAY_*` env → CLI）、API key 补齐（`FREEWAY_` 前缀 + 归一化别名 + `DEEPSEEK→LLM` 回退）以及嵌入式默认值（H2/CORS，最低优先级）。各层通过容器 **`@Value`/注入消费配置**，不 import 配置类。门控期级联在 `app/ConfigBootstrap.java`（`sysprop → env → FREEWAY_env → config.json`，与框架对齐、无 `FREEWAY_` sysprop 层），仅容器绑定前的门控（`AppModule`）使用；容器就绪后一律经 `SymbolSource`/`@Value`（含 `LlmGateFilter`/`AnalysisHealthCheck` 的每次请求/探测现算）。旧的 `ConfigStore`（data-store）和 `Config`（app）已移除。

**JDK 25+**

## 架构总览

五个 Maven 模块（含根 POM 共 6 个 reactor 工程），包路径 `com.jujin.agent.*`（父 POM: `com.jujin8.freeway:freeway-parent:1.5.3-SNAPSHOT`，freeway 依赖 `1.5.3-SNAPSHOT`，取自本地安装或 Central Snapshots）：

| 模块 | 文件数 | 职责 |
|---|---|---|
| `jujin-agent-data`（数据域） | 114 | 行情数据获取与维护：POJO/SPI、HTTP 传输、直连客户端、适配器、存储/缓存、服务（原 model+store+client+data 四合一） |
| `jujin-agent-quant`（回测域） | 70 | 选股/评分、策略定义与执行、回测引擎（原 strategy+backtest 合并） |
| `jujin-agent-analyst` | 72 | LLM 诊断引擎：AnalyseGraph、分析师、辩论、记忆 |
| `jujin-agent-app`（伞项目） | 43 | Agent 应用：HTTP handler、聊天、画像、AnalysisModule、AgentApp.main() |
| `jujin-agent-cli` | 2 | 独立 picocli CLI——通过 HTTP 访问后端（纯 JDK HttpClient） |

**依赖链:** `data ← quant` · `data ← analyst` · `all ← app(umbrella)`

**模块装配**（`AgentApp.main()`）: `FreewayApp.create(new AppModule(), new DbModule(), new DataModule(), new AnalysisModule(), new com.jujin.agent.web.HttpModule(), new FlowModule(), new HttpModule())`。其中 `AppModule`/`DataModule`/`AnalysisModule`/`web.HttpModule` 在本仓库（`app/AppModule.java`、`data/DataModule.java`、`app/analysis/AnalysisModule.java`、`app/web/HttpModule.java`——后者的 `HttpModule` 是全仓唯一路由注册点），`DbModule`/`FlowModule`/`HttpModule` 来自 freeway 框架依赖（`com.jujin.freeway.db/flow/http`——框架的 `HttpModule` 负责 WebServer 装配）。

### 子模块内工作

```bash
mvn -pl jujin-agent-data compile            # 数据域（含存储层/客户端测试）
mvn -pl jujin-agent-quant test              # 回测域（评分+回测）
mvn -pl jujin-agent-app test                # 全量集成测试
mvn install -DskipTests                     # 构建全部
```

### Freeway IoC 模式

`ModuleEx.bind(Binder)` — 三种操作：
- `b.bind(Iface.class).to(Impl.class)` — 服务绑定
- `b.contribute(Route.class).add(Route.get("/path", handler))` — HTTP 路由
- `b.contribute(RuntimeHook.class).add(...)` — 启动/关闭钩子

**约定:** `@Inject` 构造器，`.to(Xxx.class)` 式（不用 lambda），`@Inject("name")` 做具名绑定。`contribute(T.class)` 注册的插件用 `@Inject List<T>` 消费（框架不再支持注入 `Extension<T>`，Named contributions 用 `Map<String, V>`）。FlowDriver 用虚拟线程实现 DAG 并行。

### 包结构速览

```text
jujin-agent-app/src/main/java/com/jujin/agent/
├── app/          AgentApp, AgentConfigLoader, ConfigBootstrap, MetricsCollector
├── analysis/     诊断域装配（AnalysisModule — 纯 IoC 绑定 + 调度钩子）
├── web/          统一 HTTP 层（唯一路由注册点 HttpModule + 全部 handler）
│   ├── HttpModule.java    ~95 条路由全部在此注册
│   ├── ApiSupport.java / ApiException.java / LlmGate.java / LlmGateFilter.java
│   ├── handler/   MarketHandlers(行情) / Analysis*Handlers(诊断/量化) /
│   │               ChatHandlers / ProfileHandlers / SystemHandlers / MetricsHandler
│   └── event/     SseBroadcaster
├── chat/         聊天智能体、意图分类、聊天记忆
├── profile/      投资者画像、画像引导、ProfileStore、风格匹配器、选股器(V2)
└── scheduler/    ScheduleManager（常驻绑定，不依赖 LLM）
```

### 数据层

**两种模式**: (a) 旧版直连客户端——每个类自带 HTTP/TCP；(b) `SourceAdapter` SPI → `DataFeed` → `TopicNormalizer` 按可信度去重。

DataFeed 特性：
- **并行采集**: 所有匹配 adapter 并发跑，按可信度合并
- **故障转移链**: `fetch()` 按优先级尝试 adapter，返回首个命中
- **健康感知路由**: adapter 连续 3 次失败后禁用，每 5 分钟自动恢复
- 通过 `/api/datafeed?detail=adapters` 查看 `dataFeed.adapterHealth()`

核心类型: `DataCategory`（7 类）、`DataTopic`（13 个: QUOTE/KLINE_DAILY/KLINE_WEEKLY/KLINE_MONTHLY/NEWS/FINANCIALS/SENTIMENT/FUND_FLOW/SIGNALS/INDUSTRY/POLICY/LIMIT_UP/HOT_STOCKS）、`DataItem`（可信度 1-10）。

**20 个适配器**（降级优先级，在 `DataModule` 注册）:
`TencentQuoteAdapter` → `SinaQuoteAdapter` → `TencentFqKLineAdapter` → `DbKLineAdapter` → `TickFlowKLineAdapter` → `SinaKLineAdapter` → `YahooKLineAdapter` → `MootdxKLineAdapter` → `CailianPressNewsAdapter` → `EastMoneyNewsAdapter` → `GubaSentimentAdapter` → `EastMoneyFundamentalsAdapter` → `FundFlowAdapter` → `VolumePriceFundFlowAdapter` → `SignalDataAdapter` → `CninfoAnnouncementAdapter` → `InfowayFundamentalsAdapter` → `InfowayMarketSentimentAdapter` → `FuyaoDataAdapter` → `DabanAdapter`

**字段级源组合（2026-08-21）**：K 线是数据结构，各字段从不同源组合——OHLCV 腾讯真实价 + **amount 东财真实成交额**（`KLineAmountEnricher` → `EastMoneyKLineAmountClient`，push2his 间歇 CDN 封锁时降级回退腾讯 VWAP 估算）+ 复权因子东财分红推导。新闻组合：财联社（实时快讯）+ 巨潮（监管公告）+ 东财（按股新闻）三类互补。财务组合：东财 datacenter（主表+BS 合并）+ Infoway（估值，需 key）交叉。

注意: `XueqiuSentimentAdapter` 已移除（雪球公开 API 永久关闭，全部接口 404）。`NewsCacheAdapter`/`FundamentalsCacheAdapter` 已移除——回测/历史模式（asOfDate）由 `TopicCache.isFresh` 直接判定缓存可用，不再触发 live fetch（防未来数据泄漏），本地缓存读取统一走 `store/` 下 TopicCache 实现。

**直连客户端:** `TencentQuoteClient`, `MootdxClient`, `BaiduKLineClient`, `UsQuoteClient`, `UsKLineClient`, `HkQuoteClient`, `HkKLineClient`, `NewsClient`, `FundFlowClient`, `FundamentalsClient`, `CailianPressClient`, `SignalDataClient`, `CninfoClient`, `InfowayClient`, `FuyaoClient`, `DabanClient`, `HotStocksClient`, `TickFlowClient`, `EastMoneyDividendClient`, `EastMoneyKLineAmountClient`。

**持久化：**
- **KLineStore**: 二进制，`~/.jujin-agent/market/kline/{M}/{code}.bin`，56 字节/条
- **市场快照**: `store/market.mv.db` → `daily_chunk`（每交易日一个打包 BLOB，
  回测热路径主源，含价格/停牌/成交量/涨跌停区间；可独立归档/重建——删除文件重启即从 KlineStore 重建）
- **预计算因子**: 存 H2 业务库 `store/fundamentals.mv.db` 的 `precomputed_factors`/`tech_indicators`
  （2026-08 三库→两库合并，原 `store/precomputed.mv.db` 已并入，旧文件可删）
- **诊断历史**: `store/diagnosis/history/{market}_{code}.jsonl`（按股追加）
- **诊断索引**: `store/diagnosis/index/{market}_{style}.jsonl`（按风格，跨股查询）
- **记忆/反思**: `store/diagnosis/memory/{code}_{style}.json`
- **检查点**: `runtime/checkpoint/{code}_{market}.json`（24h TTL 自动清理）
- **行情数据**: `market/{news,fundflow,consensus,announcements}/{code}.jsonl`（基本面无 JSONL——存 H2 `store/fundamentals` 的 `fin_data` 表，见下）
- **基本面**: `store/fundamentals.mv.db` → `fin_data` 表（`FinDataStore`，已取代旧的逐股 JSONL 缓存）
- **板块快照**: `market/sectors/{source}_{type}.jsonl`
- **产出**: `outputs/{backtest,batch,recommendations}/...`
- 全部缓存可按 `asOfDate` 过滤。详见 `STORAGE.md`。

**HTTP 客户端注意:** 东方财富 `push2.*` 子域间歇性被 CDN 拦截。SignalDataClient、SectorCollector、FundFlowClient 各自用独立 `HttpClient` 3 次重试。板块采集时 `SectorDerivedService` 用腾讯行情 API（`qt.gtimg.cn`）作为兜底，从成分股价格推算板块表现。

### 股票身份模型

`StockIdentity(code, name, market)` → 规范指针。`StockInfo` 追加 `Exchange`、`Board`、`area`、`industry`、`conceptTags`。`StockInfoIndex`（~6000 只 A 股，5 阶段搜索）。`StockInfoEnricher`（惰性加载，经 FuyaoClient）。`DataService` 装配点。`TickerNormalizer` 标准化 CN/US/HK 代码。`GlobalQuote`（构建器）。

### 诊断引擎

DAG 定义在 `graphs/stock-diagnosis.json`（39 节点），通过 `GraphSpec.fromText()` 加载。Java 入口暴露两档（`AnalyseGraph.diagnose` / `diagnoseLight`，`medium` 保留在图定义中但未暴露）：
- **轻量**（21 节点）: 采集 → 分析师 → 质量闸 → 管家 → 计划 → 交易员 → 完整闸 → PM（跳过全部辩论/催化剂/风险）
- **完整**（39 节点）: 轻量 + 3 轮辩论 + 中立辩论 + 观察者 + 催化剂 + 2 轮风险辩论

**7 位分析师**（`AnalystRegistry` 注册）: AnalystMarket(技术面)、AnalystFundamentals(基本面)、AnalystSentiment(情绪)、AnalystNews(新闻)、AnalystPolicy(政策, CN)、AnalystLockup(解禁, CN)、AnalystHotMoney(游资, CN)；抽象基类 `AnalystPreSearch`，另有 CatalystHunter/AssumptionExtractor 辅助。

分析师失败重试（`AnalystBase.maxAttempts()`，默认 1）:
- AnalystFundamentals: 3 次
- AnalystMarket 与其余: 2 次
- 失败消息用"暂不可用"（非"重试后仍失败"——重试是真实的）

**辩论:** 牛熊辩论（可配轮数）、中立辩论（裁判）、观察者（元评审）、风险辩论（三路）。

**PM** 接收全部输入 → 5 档决策 BUY/OVERWEIGHT/HOLD/UNDERWEIGHT/SELL + 仓位% + 置信度%。仓位硬上限 `investStyle.maxPositionPct()`。

**3 个 LlmClient** 实现（同文件）: `FastLlmClient`（分析师，4096 tokens）、`DeepLlmClient`（管家/计划）、`ThinkingLlmClient`（PM 终判）。

**InvestStyleProfile** — 4 种画像（momentum/value/garp/quant）。

### 回测与择时（2026-08 调优现状）

- **择时门控** `TimingGate`：新仓按 timingScore 分级拦截——<45 全拦、45-60 缩仓 25%、60-75 缩仓 50%、≥75 放行；卖出永不拦截。**value/aigu 豁免**（value 逆向逻辑、aigu 弱市买点恰是启动点）。CLI `fa backtest --timing5/3/1` 与 `POST /api/backtest/run?timing5/3/1` 传参。
- **aigu 策略退出**：不使用 TIME_STOP（艾古有自己的退出时机判断——路线图出货/AIGU 反转/换股审视，平均持股 ~200 天），已从 `AiguStrategy` 移除 TIME_STOP 分支；硬止损实验（15%/30%）负优化已回退（`hardStop=false`，stopLoss 0.30 保持）。
- **wavePosition 因子**：红5末升段（raw 75-90）不再满分，线性降 100→40；牛市放宽系数 `bullRelax`（基准 000905 120 日动量 >15% 时降分系数=0，否则=1）——修复 52 周新高+强动量被满分误选问题。
- **chaseFilter**：追高拦截机制（近 5 日涨幅 > 25% 拦截，`TradeParams.chaseFilter`）已实现+测试，实测负优化默认关闭（=0）。
- **回测基线（2026-08-21，方案 A 标准复权，腾讯前复权 + 退市过滤 + amount 修正后）**：value +60.99%（夏普 0.57）/ garp +38.34% / aigu -6.77% / momentum -17.86%（全程 2022-10→2026-08）；2025 段 value +66.81%（夏普 1.57）/ momentum +30.11% / aigu +24.23% / garp +17.66%。**注**：2026-08-20 曾报 aigu +156.09% 等虚高基线——根因是 K 线数据混编前/后复权口径（虚假收益），已修复为腾讯前复权；value 曾因退市股误选（`ScoringSignalProvider` meta==null 兜底过滤）与 amount=0 致流动性误杀（腾讯 fqkline 无成交额，`volume×100×VWAP` 估算）两度失真。2026-08-21 方案 A 采用**标准 A 股复权**（东财分红记录推导，符合交易所除权参考价规则）——实测腾讯 qfq 除权日收益失真 ~3%（如 600188 2023-07-17 真实 -8.67% 腾讯只显 -5.81%），故旧基线 value +205.55% 等虚高，新基线为真实收益。历史因子重算走 `POST /api/precompute/factor?from=..&to=..`（MERGE 幂等，~3.5-4 分钟）。
- **艾古策略修复（2026-08-25，理论对照审计后单变量实验）**。⚠️ **口径警示**：实验中途修复了基准指数停更问题（见下条），`bullRelax`/`REL_MOMENTUM` 输入随之变化——**修复前后口径的回测数字不可直接对比**。修复后同口径终局：全程 **+44.74%**（夏普 0.44/回撤 26.3%/24 笔/胜率 75%/alpha +4.13%）、2025 段 **+25.14%**（夏普 0.63/回撤 20.9%/胜率 92%）。
  实验链 A（陈旧基准口径）：基线复现 -9.29% → ① `bearStrike≥60` 持仓即时退出（"明确买点次日放量不涨必须回避"纪律化）+9.25%（保留）→ ② `counterStrike≥40` 入场门控 -44.22%（回滚：评分快照滞后 10 日，稀疏事件硬门控=突破后追认+踏空）→ ③ 新增 `EFFECTIVE_VOLUME` 有效放量因子（放量强度×攻击目标[上方套牢密集区/低位天量]×方向确认；VOLUME/MOMENTUM 让位）→ +13.70% → ④ 新增 `VOLUME_STRUCTURE` 量K线化因子（平滑量序列箱体突破+量势健康度，替换 VOL_UNIFORM）+ PATTERN_123 三波量均衡调制 → 报 +99.18%/alpha+13.2%（隔离实验称增益来自量K线化；**后被证实含陈旧基准失真，修复指数数据后同配置复测 +34.46%**）。
  实验链 B（修复后口径）：④ 配置 +34.46% → ⑤ 新增 `ANOMALY` 逆常性因子上位（"正无庄逆有庄"总纲：该跌不跌+破位收回+缩量抗跌，需基准日收益对齐；ACCUMULATION 减半/REVERSAL 归零让位）→ **+44.74%，复验精确一致，为最终采纳配置**。
  工程教训：新增 Factor 枚举须同时登记 `DATA_DEPS`+`CATEGORY_MAP`（漏登会在策略自检 NPE 静默回退 value——已补 CATEGORY_MAP 覆盖断言）；结果一律按 runId 取结果文件核验（`/latest` 会被并发其他策略回测污染）；跨数据口径的回测结论不可比。
- **复权基准时效检测（方案 C）**：前复权数据以最新价为基准，股票除权后整体过期。`AdjustmentDriftDetector`（data/db）检测"相邻交易日跳空超板上限"（主板 10%/双创 20% + 1% 余量，排除停牌复牌/次新股<60交易日）判定失效；`DataCollector.collectDrifted()` 定向重采失效股，随每日 15:30 collect 调度任务运行；另有 `weekly-collect` 调度（默认周六 14:00，`agent.scheduler.weekly-collect`）定期全量重采 + 因子重算兜底——避免每次分红后盲目全市场重采。
- **市场上下文指数采集（2026-08-25 接入）**：`DataCollector.collectIndexes()` 每日 collect 链首位运行（先于因子预计算），腾讯 fqkline 拉 6 个指数日线（sh000905/000300/000016/000906、sz399001/399006，45 日增量窗口）→ `KlineStore.upsertIndex` 落 `CN/index/` 子目录；手动补采走 `POST /api/data/collect?scope=index`。历史缺陷：`upsertIndex` 曾全库零调用方、指数文件停更于一次性回填（08-11），致 REL_MOMENTUM/bullRelax 静默消费陈旧基准；另 sanitize 的 CN 量能上限（1 亿手）对"成分股合计成交量"级别的指数 bar 全量误杀——index 路径上限放宽至千亿。
- **方案 A：真实价 + 复权因子表（2026-08-21 升级）**：`KlineStore` 改存**不复权真实价**（腾讯 day，永不漂移），`AdjFactorStore`（data/db，`market/kline/adj/{code}.jsonl`）存标准累计复权因子变化点——由东财分红送转记录（`EastMoneyDividendClient`）推导，`f=P_pre×(1+S)/(P_pre-D)` 累乘，符合交易所除权参考价规则；读取时 `KlineStore.query` 按 `adjPrice(t)=day(t)×C(t)/C(最新)` 转前复权（`queryRaw` 供真实价）。**新分红只需追加因子变化点，K 线零重采**（替代方案 C 的漂移检测）。

**记忆/反思:** Phase A 存储 → Phase B 回顾。工作日 06:00 自动反思（cron `0 6 * * 1-5`）。`lastReflections` 持久化到磁盘，重启后保持连续性。

### 聊天智能体 & 画像系统

- **聊天**（`chat/`）: `ChatAgent`、`IntentClassifier`、`ChatMemory`、`ChatHandlers`
- **画像**（`profile/`）: `ProfileGuidanceAgent`、`ProfileStore`、`StyleMatcher`、`StockPicker`

### CLI

picocli CLI（`Fa.java`，`Fa.java` 内 `@Command(version="0.1.3")`）— 40 个子命令: `diag|d`、`quote|q`、`kline|k`、`indicator|i`、`search|s`、`watchlist|w`、`portfolio|pf`（嵌套 `execute|x`）、`overview`、`screen`、`backtest|b`、`strategy`（嵌套 `check`，`--full` 完整自检）、`score`、`compare`、`sentiment`、`alerts`、`collect`、`pulse`、`dag`、`datafeed|df`、`status`、`metrics`、`scheduler`、`memory|mem`（嵌套 `list/show/reflect/delete`）、`history|hist`（嵌套 `range`）、`rerun`、`trend`、`report`、`batch`、`latest`、`stats`、`recent`、`sector`（嵌套 `trend/acc`）、`profile`（嵌套 `get/update/guidance-*`）、`data`（嵌套 `stats/freshness`）、`pc-factor|pcf`、`pc-tech|pct`、`pc-ready|pcrd`、`pc-status|pcs`、`pc-reset|pcr`、`help`。

### 前端

Vue 3 + TS + Vite 8。依赖: naive-ui ^2.44, lightweight-charts ^5.2, pinia ^3.0, vue-router ^4.6, vue-tsc ^3.3。

**Vue Router**（懒加载视图）— `router/index.ts` 含 6 条路由: Home、Chat、Backtest、Batch、Sector、Settings。

**Pinia stores** 拆为 4 文件：
- `stores/market.ts` — 行情快照、K 线数据、自选
- `stores/diagnosis.ts` — 诊断状态、事件流、历史
- `stores/ui.ts` — 主题（亮/暗）、布局状态
- `stores/notification.ts` — toast/通知栈（经 SSE `connectEvents()`）

**视图**（`views/`）: `HomeView.vue`、`ChatView.vue`、`BacktestView.vue`、`BatchView.vue`、`SectorView.vue`、`SettingsView.vue`（独立 Naive UI 配置面板 + localStorage）。

**组件**（`components/`）: `layout/AppHeader.vue`、`KLineChart.vue`、`DiagnosisPanel.vue`、`SectorPanel.vue`、`BacktestNavChart.vue`。

**App.vue** — 轻量壳: `NConfigProvider` 包裹 `AppHeader` + `<router-view>`，支持 `keep-alive`。

开发服务器代理 `/api` → `:8080`。

## API 端点速查

全部路由注册于 `web/HttpModule.java`（唯一注册点，恒注册；LLM 依赖段经 `addLlm` 断言白名单）——grep `Route.get/post/delete` 获取精确参数。LLM 未配置 key 时由 `LlmGateFilter` 对白名单路径统一返回 503：

**行情域**（`web/handler/MarketHandlers`）— A 股行情/批量/K 线/指标/选股/采集/统计/新鲜度/板块/预警/自选，美/港股行情/批量/K 线/指标/自选：
`GET /api/quote/{code}`、`GET /api/quotes/batch`、`GET /api/quote/{code}/kline`、`GET /api/screen`、`POST /api/data/collect`、`GET /api/data/stats`、`GET /api/data/freshness`、`POST /api/data/backfill`（含 `GET /api/data/backfill/progress`、`DELETE /api/data/backfill`）、`GET /api/data/readiness`、`GET /api/sectors/trend`、`GET /api/sectors/acceleration`、`GET/POST /api/alerts`、`GET /api/alerts/remove`、`GET/POST /api/watchlist/{market}`、`/api/us/quote|quotes/batch|watchlist|kline|indicator`、`/api/cn/indicator/{code}/{name}`、`/api/hk/quote|quotes/batch|watchlist|kline|indicator`。

**诊断/量化/运维**（`web/handler/Analysis*Handlers`）— 诊断 CN/US/HK（均带 `/stream`）:
`GET /api/search`、`GET /api/memory`、`GET/DELETE /api/memory/{code}`、`POST /api/memory/{code}/reflect`、`GET /api/analysis/{code}`、`GET /api/analysis/{code}/stream`、`GET /api/analysis/{code}/latest|trend|report|history`、`POST /api/analysis/{code}/rerun`、`GET /api/analysis/history|stats|latest`、`GET /api/analysis/batch/{market}`、`POST /api/analysis/batch/status`、`GET /api/analysis/health`、`GET /api/health/all`、`GET /api/us/analysis/{ticker}[+ /stream]`、`GET /api/hk/analysis/{code}[+ /stream]`、`GET /api/compare`、`GET /api/sentiment/{market}`、`GET /api/pulse/{code}`、`GET /api/watchlist/overview/{market}`、`GET /api/portfolio`、`POST /api/portfolio/execute`、`GET /api/dag`、`GET /api/datafeed`（支持 `?detail=adapters`）、`GET /api/strategy/score/{code}`、`GET /api/strategy/health`（`?mode=quick|full` 策略自检）、`GET /api/precompute/readiness|status|tech-status`、`POST /api/precompute/factor|tech|reset|reset/tech`、`GET /api/scheduler`、`POST /api/scheduler/{id}/run`。

策略回测：
- `POST /api/backtest/run` — 策略回测（`?strategy=momentum|value|garp|aigu` 等）
- `GET /api/backtest/progress`、`GET /api/backtest/results`、`GET /api/backtest/results/{runId}`、`GET /api/backtest/latest` — 结果查询
- `GET /api/backtest/{code}` — 单股回测；`GET /api/backtest/batch/{market}[+ /csv]` — 批量回测

批量：`POST /api/batch/run`、`GET /api/batch/status|scores|recommendations`、`DELETE /api/batch`。

**画像/聊天/系统**（`web/handler/ProfileHandlers`、`ChatHandlers`、`SystemHandlers`）— `GET/PUT /api/profile`、`POST /api/profile/guidance/start|answer|confirm`、`POST /api/chat`、`GET /api/chat/history`、`DELETE /api/chat/session`、`GET /api/metrics`、`GET /api/events/stream`（SSE）。

基础设施: `GET /healthz`（框架级 HealthCheck）。

## 补充文档

`STORAGE.md` — 数据模型全貌：目录布局（六层生命周期分层）、K 线二进制格式、JSONL 缓存格式、文件生命周期。
`docs/strategy-design.md` — 策略与回测架构：四种策略（动量/价值/GARP/艾古 aigu）、因子体系、校准流程。
`docs/configuration.md` — 完整配置参考：全部配置键（LLM/诊断/HTTP/CLI）、默认值、app-as-provider 解析机制。
