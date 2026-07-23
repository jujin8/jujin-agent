# CLAUDE.md

本项目工作指南。

## 前置指令

> **Freeway 框架**: 自研 IoC/HTTP/Boot 框架，不是 Spring。源码在隔壁 `../freeway-2/`。
> 1. 只改 jujin-agent，不动 freeway-2。框架能力通过版本升级获取。
> 2. 优先使用 Freeway 原生机制（freeway-log.properties、Route、RuntimeHook），不要绕过框架手动造 handler/route。
> 3. Freeway snapshot 从 Central Snapshots 拉：`https://central.sonatype.com/repository/maven-snapshots/`
> 4. 实现前先读 freeway-2 的测试用例——测试代码就是 API 文档。
> 5. 代码审查要验证计算逻辑，不只眼看表面命名。

## 构建与运行

```bash
mvn -pl jujin-agent-app exec:java -Dexec.mainClass=com.jujin.agent.app.AgentApp  # 启动后端
mvn -pl jujin-agent-app package -DskipTests && java -jar target/jujin-agent.jar   # uber-jar
mvn -pl jujin-agent-cli package -DskipTests
java -jar jujin-agent-cli/target/jujin-agent-cli-*.jar diagnose 600519              # CLI
cd jujin-agent-frontend && npm install && npm run dev                                # 前端 :3000，/api → :8080
mvn test                                                                             # 全部测试
mvn -pl jujin-agent-app test -Dtest=XxxTest                                          # 单项测试
```

**测试**: 真集成测试（实盘 API，无 mock/stub）。路径 `src/test/java/com/jujin/agent/{data,app,profile}/`。

**日志**: SLF4J → JUL（java.util.logging），由 `jujin-agent-app/src/main/resources/freeway-log.properties` 统一配置（root INFO; `com.jujin.freeway`=WARNING; `com.jujin.agent`=INFO）。JUL 级别名——DEBUG=FINE。文件日志（含轮转）由 Freeway 原生接管，详见 `docs/configuration.md`。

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

**配置提供者 = 应用入口。** `AgentConfigLoader`（`app/AgentConfigLoader.java`，在 `AgentApp.main` 中通过 `.config(...)` 注入）是唯一配置来源：生成完整 `AppConfig`——合并 `~/.jujin-agent/config.json`（嵌套键扁平化 + UPPER_SNAKE 别名）、框架级联（application.* → profiles → `FREEWAY_*` env → CLI）以及 API key 补齐（`FREEWAY_` 前缀 + `DEEPSEEK→LLM` 回退）。各层通过容器 **`@Value`/注入消费配置**，不 import 配置类。解析级联在 `app/ConfigBootstrap.java`（`sysprop → FREEWAY_sysprop → env → FREEWAY_env → config.json`），同时被 `AgentConfigLoader` 和容器绑定前的门控（`AppModule`/`AnalysisModule`/`AgentApp`）使用。旧的 `ConfigStore`（data-store）和 `Config`（app）已移除。

**JDK 25+**

## 架构总览

五个 Maven 模块，包路径 `com.jujin.agent.*`（父 POM: `com.jujin8.freeway:freeway-parent:1.3.1`），数据层拆为 4 个子模块：

| 模块 | 文件数 | 职责 |
|---|---|---|
| `jujin-agent-data-model` | 25 | POJO + SPI 接口 + 工具类，**零依赖** |
| `jujin-agent-data-store` | 15 | 存储层、缓存、采集服务（依赖 model） |
| `jujin-agent-data-client` | 21 | HTTP 客户端 + 适配器（依赖 model） |
| `jujin-agent-data`（组合） | 37 | 编排、指标、选股器、跨层协调 |
| `jujin-agent-strategy` | 1,888 | 量化评分：批量评分、推荐、策略定义、因子工具 |
| `jujin-agent-analyst` | 7,235 | LLM 诊断引擎：AnalyseGraph、分析师、辩论、记忆 |
| `jujin-agent-backtest` | 2,379 | 组合回测：引擎、3 种交易策略、权重校准 |
| `jujin-agent-app`（伞项目） | 5,648 | Agent 应用：HTTP handler、聊天、画像、AnalysisModule、AgentApp.main() |
| `jujin-agent-cli` | 1,350 | 独立 picocli CLI——通过 HTTP 访问后端（纯 JDK HttpClient） |

**依赖链:** `model ← {store,client} ← data ← strategy` · `data ← analyst` · `data+strategy ← backtest` · `all ← app(umbrella)`

**模块装配**（`AgentApp.main()`）: `AppModule` + `DataModule` + `AnalysisModule` + `FlowModule` + `HttpModule`。

### 子模块内工作

```bash
mvn -pl jujin-agent-data-model compile     # 仅 POJO 层
mvn -pl jujin-agent-data-store compile     # 存储层
mvn -pl jujin-agent-data compile           # 组合数据模块
mvn -pl jujin-agent-strategy test          # 仅评分测试
mvn -pl jujin-agent-app test               # 全量集成测试
mvn install -DskipTests                    # 构建全部
```

### Freeway IoC 模式

`ModuleEx.bind(Binder)` — 三种操作：
- `b.bind(Iface.class).to(Impl.class)` — 服务绑定
- `b.contribute(Route.class).add(Route.get("/path", handler))` — HTTP 路由
- `b.contribute(RuntimeHook.class).add(...)` — 启动/关闭钩子

**约定:** `@Inject` 构造器，`.to(Xxx.class)` 式（不用 lambda），`@Inject("name")` 做具名绑定。`List<T>` 和 `Extension<T>` 可注入。FlowDriver 用虚拟线程实现 DAG 并行。

### 包结构速览

```text
backend/src/main/java/com/jujin/agent/
├── app/          AgentApp, Config, MetricsCollector, DiagnosticContext, MetricEvent,
│                 ApiVersioning, ProfileHandlers
├── analysis/     诊断引擎（AnalyseGraph, LlmClient×3, DiagnosisMemory,
│                 DiagnosisStoreV2, InvestStyleProfile, BacktestService,
│                 PortfolioService, KEY, NodeOutput, CompletenessGate...）
│   ├── analyst/   8 位分析师（Market/技术面, Fundamentals/基本面, Sentiment/情绪,
│   │               News/新闻, Policy/政策, Lockup/解禁, HotMoney/游资
│   │               + PreSearch, CatalystHunter, AssumptionExtractor, Tools）
│   ├── debate/    牛熊辩论、中立辩论、观察者、风险辩论、辩论摘要
│   ├── manager/   研究管家 ResearchManager
│   └── handler/   ~12 个路由处理组
├── chat/         聊天智能体、意图分类、聊天记忆、ChatHandlers
├── profile/      投资者画像、画像引导、ProfileStore、风格匹配器、选股器(V2)
└── data/         行情数据层（见下）
```

### 数据层

**两种模式**: (a) 旧版直连客户端——每个类自带 HTTP/TCP；(b) `SourceAdapter` SPI → `DataFeed` → `TopicNormalizer` 按可信度去重。

DataFeed 特性：
- **并行采集**: 所有匹配 adapter 并发跑，按可信度合并
- **故障转移链**: `fetch()` 按优先级尝试 adapter，返回首个命中
- **健康感知路由**: adapter 连续 3 次失败后禁用，每 5 分钟自动恢复
- 通过 `/api/datafeed?detail=adapters` 查看 `dataFeed.adapterHealth()`

核心类型: `DataCategory`（7 类）、`DataTopic`（11 个）、`DataItem`（可信度 1-10）。

**18 个适配器**（降级优先级，在 `DataModule` 注册）:
`TencentQuoteAdapter` → `SinaQuoteAdapter` → `DbKLineAdapter` → `SinaKLineAdapter` → `YahooKLineAdapter` → `MootdxKLineAdapter` → `CailianPressNewsAdapter` → `NewsCacheAdapter` → `FundamentalsCacheAdapter` → `EastMoneyNewsAdapter` → `GubaSentimentAdapter` → `EastMoneyFundamentalsAdapter` → `FundFlowAdapter` → `SignalDataAdapter` → `CninfoAnnouncementAdapter` → `InfowayFundamentalsAdapter` → `InfowayMarketSentimentAdapter` → `FuyaoDataAdapter`

注意: `XueqiuSentimentAdapter` 已移除（雪球公开 API 永久关闭，全部接口 404）。

**直连客户端:** `TencentQuoteClient`, `MootdxClient`, `BaiduKLineClient`, `UsQuoteClient`, `UsKLineClient`, `HkQuoteClient`, `HkKLineClient`, `NewsClient`, `FundFlowClient`, `FundamentalsClient`, `CailianPressClient`, `SignalDataClient`, `CninfoClient`, `InfowayClient`, `FuyaoClient`。

**持久化：**
- **KLineStore**: 二进制，`~/.jujin-agent/market/kline/{M}/{code}.bin`，56 字节/条
- **诊断历史**: `store/diagnosis/history/{market}_{code}.jsonl`（按股追加）
- **诊断索引**: `store/diagnosis/index/{market}_{style}.jsonl`（按风格，跨股查询）
- **记忆/反思**: `store/diagnosis/memory/{code}_{style}.json`
- **检查点**: `runtime/checkpoint/{code}_{market}.json`（24h TTL 自动清理）
- **行情数据**: `market/{news,fundamentals,fundflow,consensus,announcements}/{code}.jsonl`
- **板块快照**: `market/sectors/{source}_{type}.jsonl`
- **产出**: `outputs/{backtest,batch,recommendations}/...`
- 全部缓存可按 `asOfDate` 过滤。详见 `STORAGE.md`。

**HTTP 客户端注意:** 东方财富 `push2.*` 子域间歇性被 CDN 拦截。SignalDataClient、SectorCollector、FundFlowClient 各自用独立 `HttpClient` 3 次重试。板块采集时 `SectorDerivedService` 用腾讯行情 API（`qt.gtimg.cn`）作为兜底，从成分股价格推算板块表现。

### 股票身份模型

`StockIdentity(code, name, market)` → 规范指针。`StockInfo` 追加 `Exchange`、`Board`、`area`、`industry`、`conceptTags`。`StockInfoIndex`（~6000 只 A 股，5 阶段搜索）。`StockInfoEnricher`（惰性加载，经 FuyaoClient）。`DataService` 装配点。`TickerNormalizer` 标准化 CN/US/HK 代码。`GlobalQuote`（构建器）。

### 诊断引擎

DAG 定义在 `graphs/stock-diagnosis.json`（~30 节点），通过 `GraphSpec2.fromText()` 加载。三种模式：
- **轻量**（8 节点）: 采集 → 分析师 → 质量闸 → 管家 → 计划 → 交易员 → 完整闸 → PM
- **中等**: 轻量 + 1 轮辩论
- **完整**（30 节点）: 3 轮辩论 + 中立辩论 + 观察者 + 催化剂 + 2 轮风险辩论

**8 位分析师:** Market(技术面)、Fundamentals(基本面)、Sentiment(情绪)、News(新闻)、Policy(政策, CN)、Lockup(解禁, CN)、HotMoney(游资, CN)，另有 CatalystHunter/AssumptionExtractor 辅助。

分析师失败重试：
- FundamentalsAnalyst: 最多 3 次
- MarketAnalyst: 最多 2 次
- 其余: 最多 2 次（基准 1 次）
- 失败消息用"暂不可用"（非"重试后仍失败"——重试是真实的）

**辩论:** 牛熊辩论（可配轮数）、中立辩论（裁判）、观察者（元评审）、风险辩论（三路）。

**PM** 接收全部输入 → BUY/HOLD/SELL + 仓位% + 置信度%。仓位硬上限 `investStyle.maxPositionPct()`。

**3 个 LlmClient** 实现（同文件）: `FastLlmClient`（分析师，4096 tokens）、`DeepLlmClient`（管家/计划）、`ThinkingLlmClient`（PM 终判）。

**InvestStyleProfile** — 4 种画像（momentum/value/garp/quant）。

**记忆/反思:** Phase A 存储 → Phase B 回顾。每日 06:00 自动反思。`lastReflections` 持久化到磁盘，重启后保持连续性。

### 聊天智能体 & 画像系统

- **聊天**（`chat/`）: `ChatAgent`、`IntentClassifier`、`ChatMemory`、`ChatHandlers`
- **画像**（`profile/`）: `ProfileGuidanceAgent`、`ProfileStore`、`StyleMatcher`、`StockPicker`

### CLI

picocli CLI（`Fa.java`）— 30+ 子命令: `diagnose|d|diag`、`quote|q`、`kline|k`、`indicator|i`、`search|s`、`watchlist|w`、`portfolio|pf`、`overview`、`screen`、`backtest|b`、`compare`、`sentiment`、`alerts`、`collect`、`pulse`、`dag`、`datafeed|df`、`status`、`metrics`、`memory|mem`、`history|hist`、`rerun`、`sector`、`trend`、`report`、`batch`、`latest`、`health-all`、`stats`、`recent`、`profile`、`data`、**`calibrate|cal`**、**`weights`**。

关键命令：
- `fa b --strategy momentum --from 2025-10 --to 2026-07 --topN 5` — 策略回测
- `fa cal --strategy value --steps 2` — 权重校准（网格搜索 + 自动保存）
- `fa weights` — 查看当前生效权重
- `fa weights --reset momentum` — 重置为内置默认

### 前端

Vue 3 + TS + Vite 8。依赖: naive-ui ^2.44, lightweight-charts ^5.2, pinia ^3.0, vue-router ^4.6, vue-tsc ^3.3。

**Vue Router**（懒加载视图）— `router/index.ts` 含 7 条路由: Home、Diagnosis、Chat、Backtest、Batch、Sector、Settings。

**Pinia stores** 拆为 4 文件：
- `stores/market.ts` — 行情快照、K 线数据、自选
- `stores/diagnosis.ts` — 诊断状态、事件流、历史
- `stores/ui.ts` — 主题（亮/暗）、布局状态
- `stores/notification.ts` — toast/通知栈（经 SSE `connectEvents()`）

**视图**（`views/`）: `HomeView.vue`、`DiagnosisView.vue`、`ChatView.vue`、`BacktestView.vue`、`BatchView.vue`、`SectorView.vue`、`SettingsView.vue`（独立 Naive UI 配置面板 + localStorage）。

**组件**（`components/`）: `layout/AppHeader.vue`、`KLineChart.vue`、`ChatView.vue`、`SectorPanel.vue`。

**App.vue** — 轻量壳: `NConfigProvider` 包裹 `AppHeader` + `<router-view>`，支持 `keep-alive`。

开发服务器代理 `/api` → `:8080`。

## API 端点速查

路由分布在 3 个模块——grep `Route.get/post/delete` 获取精确参数：

**DataModule** — A 股行情/批量/K 线/指标/选股/采集/统计/新鲜度/板块，美/港股行情/批量/K 线/指标/自选，预警 CRUD，自选。

**AnalysisModule** — 诊断 CN/US/HK（均带 `/stream`）、`/latest`、`/history`、`/trend`、`/report`、`/rerun`、`/batch/{market}`、`/batch/status`、`/compare`、`/backtest`、`/portfolio/execute`、`/memory`、`/memory/{code}/reflect`、`/search`、`/sentiment`、`/pulse`、`/watchlist/overview`、`/dag`、`/analysis/health`、`/health/all`、`/datafeed`（支持 `?detail=adapters`）、`/analysis/stats`、`/analysis/latest`。

策略回测与校准（v0.0.10 新增）：
- `POST /api/backtest/run?strategy=momentum&topN=5&start=...&end=...` — 策略回测
- `GET /api/backtest/latest` — 最近回测结果
- `POST /api/batch/calibrate?strategy=value&steps=2&trainStart=...` — 权重校准
- `GET /api/batch/weights` — 当前生效权重（内置/校准/最终）
- `POST /api/batch/weights/reset?strategy=momentum` — 重置默认

**AppModule** — `/api/profile`、`/api/profile/guidance/*`、`/api/chat`、`/api/chat/history`、`/api/chat/session`、`/api/metrics`、`/api/events/stream`。

基础设施: `GET /healthz`。

## 补充文档

`STORAGE.md` — 数据模型全貌：目录布局（六层生命周期分层）、K 线二进制格式、JSONL 缓存格式、文件生命周期。
`docs/strategy-design.md` — 策略与回测架构：三种策略、因子体系、校准流程。
`docs/configuration.md` — 完整配置参考：全部配置键（LLM/诊断/HTTP/CLI）、默认值、app-as-provider 解析机制。
