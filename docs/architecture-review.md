# jujin-agent 架构与模块构成审视

> 日期：2026-08 | 版本：v0.0.15 | 范围：9 个 Maven 模块（293 个 Java 文件）+ 前端 + CLI
> 目的：按**职责**审视模块边界，提出「统一 HTTP 层、数据模块归并、回测域合并」的重构方案。
> 结论先行：**9 → 4 个后端模块**——数据域（四合一）、回测域（选股+策略+回测合并）、诊断域（analyst）、应用壳（app，含统一 HTTP 层）。
>
> **状态（v0.0.17 更新）**：本报告描述的重构已落地。文中提到的 `MultiStrategySignalProvider`、
> `ScoreUtils`、`WalkForwardRunner` 等类已在后续策略体系重构（StrategyPlugin 体系）中删除。
> 本文档作为历史架构评审记录保留，具体类引用不再对应现行代码。

---

## 一、现状盘点（事实）

### 1.1 模块与依赖链

```text
jujin-agent-data-model   (32)  POJO + SPI + 工具 + HTTP 传输接口 + 应用事件      ← 名义"零依赖"
jujin-agent-data-store   (22)  存储(db) + 缓存 + TopicDataResolver + 3 个 adapter
jujin-agent-data-client  (22)  19 个直连客户端 + 限流器 + 2 个 adapter
jujin-agent-data         (43)  编排/指标/选股/采集 + 15 个 adapter + 唯一数据模块装配点
jujin-agent-strategy     (19)  量化评分：批量评分、推荐、策略定义(4)、因子工具    ← 选股域
jujin-agent-analyst      (71)  LLM 诊断引擎                                    ← 诊断域
jujin-agent-backtest     (47)  回测引擎、4 交易策略、权重校准                    ← 回测域
jujin-agent-app          (35)  伞项目：装配 + HTTP + 聊天 + 画像 + 调度
jujin-agent-cli          (2)   picocli，纯 HTTP 访问后端
```

依赖方向：`model ← {store, client} ← data ← {strategy, analyst, backtest} ← app`，共 5 层。

### 1.2 装配点（ModuleEx 实现只有 3 个）

| 装配点 | 位置 | 内容 |
|---|---|---|
| `DataModule` | data 模块 | ~50 个 IoC 绑定 + 21 个 adapter 注册 + **30 条路由** + 3 个 RuntimeHook |
| `AnalysisModule` | app 模块 | ~45 个 IoC 绑定（analyst/strategy/backtest 全部服务）+ **57 条路由** + LLM 门控 + 调度器 + 健康检查 + 清理任务 |
| `AppModule` | app 模块 | 数据库、画像/聊天绑定、**13 条路由**、SSE/事件桥、ErrorHandler、静态资源 |

strategy / analyst / backtest 三个 Maven 模块**没有自己的装配点**——它们的类全部由 app 模块的 `AnalysisModule` 绑定。**Maven 模块边界与 IoC 装配边界完全脱节**。

### 1.3 HTTP 层现状（~100 条路由，5 种组织方式）

- 路由注册散落 3 处：`DataModule` 30 条、`AnalysisModule` 57 条、`AppModule` 13 条。
- Handler 组织方式 5 种：单文件嵌套类（`DataHandlers` 501 行）、10 文件多类（`analysis/handler/*`）、独立 Handler（Chat/Profile/Metrics）、内联 lambda 9 处、条件注册（LLM 未配置时 `AnalysisModule` 注册 18 条 503 占位、`AppModule` 3 条——双份路径清单 + 双份文案）。
- 错误处理双轨：全局 `ErrorHandler` 与各 handler 自带 `try/catch` 吐 `e.getMessage()`（审计 E2，12 处）。
- 参数解析/序列化散落：`DataUtils.pathVar/queryParam/intParam`（model）、`AnalysisSerialization`、各 handler 手写 `toMap()`。

### 1.4 数据层现状（4 个模块，边界是"物理"的，不是"逻辑"的）

- 四模块包名全是 `com.jujin.agent.data.*`——artifact 边界没有包名背书。
- adapter 21 个分散 3 模块（client 2、store 3、data 16），装配只在 `DataModule`；`InfowayClient` 孤悬在 data 模块。
- store 模块职责混杂（db 存储 + 缓存 + adapter + TopicDataResolver）。
- model 模块被污染：HTTP 传输（`HttpGateway`/`HttpExecutor`）、应用事件（`AgentEvent`/`MetricEvent`/`DiagnosticContext`）、引用 `HttpContext` 的工具（`DataUtils`）、存储路径（`StoragePaths`）。
- 上层穿透存储层：strategy 直接 import store 的 7 个类、analyst 5 个、backtest 4 个；`MarketDataGateway/DataFeed` 只是行情一条路径的门面。
- 配置漂移：`PrecomputedFactorStore.jdbcUrl` 双硬编码 `user.home` 出现在 `AppModule.java:44-48`。

### 1.5 回测域现状（strategy ↔ backtest 的真实耦合）

- **单向强依赖**：backtest → strategy 共 7 个类：`Factor`、`FactorEngine`、`FactorPrecomputeService`、`SectorHeatService`、`StockFactors`、`StockScore`、`StrategyDef`。strategy 不反向依赖 backtest，也不依赖 analyst（pom 验证）。
- **"策略"被硬拆两半**：4 个策略的**评分定义**（`strategy/def/{Momentum,Value,Garp,Aigu}StrategyDef`）在 strategy 模块，**交易执行**（`backtest/trade/{Momentum,Value,Garp,Aigu}Strategy`）在 backtest 模块。运行时靠 `MultiStrategySignalProvider` 以 `Map<StrategyDef, TradingStrategy>` + `Map<StrategyDef, ScoringSignalProvider>` **把 StrategyDef 当配对键**把两半粘合（`backtest/MultiStrategySignalProvider.java:32-37,65`）。
- 概念重复的印证：`BatchDiagnosisService`（strategy 模块）名字带 Diagnosis，实际是**全量量化评分 + 荐股**（两阶段：无 LLM 的 5534 只纯计算评分 → `RecommendationService.generate`），与诊断域（analyst）语义冲突；"top N 进 LLM 诊股"的编排在 app 层（`AnalysisDiagnosisHandlers.BatchDiagnose`）。
- 回测内的"选股"：`UniverseFilter`、`trade/Candidates`、`DefaultFilter`（标的池过滤）在 backtest 模块——与 strategy 的全市场评分选股同属"选股"概念。
- analyst 与 strategy/backtest **互不依赖**（pom + import 双向验证）——诊断域与回测域是干净的两个域。

---

## 二、问题诊断

| # | 问题 | 证据 | 后果 |
|---|---|---|---|
| P1 | 数据层 4 模块边界虚设 | adapter/client 跨 3 模块、装配全在 data、包名无区分 | 改存储格式要动 4 个 pom；类搬移要改 artifact 依赖 |
| P2 | model 模块职责污染 | HttpGateway/HttpExecutor/AgentEvent/MetricEvent/DataUtils 都在 model | "零依赖"名不副实；app 概念下沉底层，循环依赖温床 |
| P3 | 装配与模块脱节 | strategy/analyst/backtest 无 ModuleEx；AnalysisModule 一人绑定 45+ 类 | god-module；模块可独立编译但无法独立运行/测试 |
| P4 | HTTP 层 5 种组织方式并存 | 3 处注册 + 嵌套类/多文件/lambda/条件注册 | 新端点无固定套路；门控双份清单易漂移 |
| P5 | 错误处理双轨 | 全局 ErrorHandler 与 12 处 handler 自带 catch 并存 | 审计 E2：泄漏 `e.getMessage()`（路径/SQL/上游文本） |
| P6 | 数据访问无门面 | strategy/analyst/backtest 直达 KlineStore/PrecomputedFactorStore 等 | 存储实现细节泄漏到 3 个上层模块 |
| P7 | **回测域被拆成两个模块** | 4 个策略的定义与执行分居 strategy/backtest，靠 Map 键配对；选股概念两处（全市场评分 vs 回测标的池） | 策略改动（因子/交易规则联动）跨两模块；模块边界与职责域不符 |

---

## 三、目标架构（按职责：9 → 4 后端模块）

```text
jujin-agent-data       数据域  行情数据获取与维护（model+store+client+data 四合一，119 文件）
jujin-agent-quant      回测域  选股/评分 + 策略定义与执行 + 回测引擎（strategy+backtest 合并，66 文件）
jujin-agent-analyst    诊断域  个股诊断引擎 + 诊断报告（71 文件，不动）
jujin-agent-app        应用壳  装配 + 统一 HTTP 层 + 聊天/画像/调度 + 配置
jujin-agent-cli        （2 文件，不变）
```

依赖链（3 层，analyst 与 quant 互不依赖）：

```text
data ← quant ← app
data ← analyst ← app
```

### 3.1 回测域合并评估（本报告核心结论）

**结论：不是"提取"，是"合并"**——回测引擎（`jujin-agent-backtest`）**已经是独立模块**；真正的问题是"选股/评分"（strategy）与"回测"（backtest）分属两个模块，却属于**同一个职责域**。

支持合并的论据：

1. **运行时强配对**：`MultiStrategySignalProvider` 用 `Map<StrategyDef, TradingStrategy>` 把评分定义与交易执行粘合——一个策略的两个层面（信号生成 vs 交易执行）被 artifact 边界硬拆，未来任何"调因子 → 改交易规则"的联动都要跨两个 pom 改。
2. **选股概念两处**：全市场评分选股（strategy 的 FactorEngine/BatchScoreEngine）与回测标的池过滤（backtest 的 UniverseFilter/Candidates/DefaultFilter）是同一职责的两种场景。
3. **依赖单向且收敛**：backtest 依赖 strategy 的 7 个类全是评分/因子/策略定义——合并后这些 import 变模块内引用，取消一个 pom 依赖点。
4. **装配一致**：两者都由 `AnalysisModule` 绑定，无独立装配点；合并后可在模块内建一个 `QuantModule`（或并入 AnalysisModule 的绑定清单），装配边界与模块边界对齐。
5. **无冲突可干净合并**：已核查 strategy 与 backtest **无同名类、无 resources 冲突**，纯 `git mv` + pom 并集。

不合并的代价：每次策略参数/因子调整要跨两个模块改代码 + 文档中"策略"概念分散（`StrategyDef` 评分定义 vs `TradingStrategy` 交易执行 vs analyst 的 `InvestStyleProfile` 画像）。

合并后的命名：**`jujin-agent-quant`**（推荐——职责涵盖评分+推荐+回测，不止"回测"两字）或 `jujin-agent-backtest`（沿用用户叫法，strategy 并入）。规模 66 文件 + 11 个测试，中等可接受。

### 3.2 数据域：`jujin-agent-data` 四合一

合并后单模块按包分层：

```text
data/model/     纯 POJO（KLineBar、StockIdentity、GlobalQuote…）
data/spi/       SourceAdapter、DataSpec
data/http/      HttpGateway、HttpExecutor、DefaultHttpGateway（传输收敛一处）
data/client/    20 个直连客户端（含 InfowayClient 归位）+ EastMoneyRateLimiter
data/adapter/   21 个 adapter（3 处归并）
data/store/     KlineStore、MarketDailyStore、FinDataStore、各 Cache、TopicDataResolver、DataSession
data/service/   MarketDataGateway、DataFeed、QuoteService、采集/回填/指标/选股/板块服务
data/utils/     DataUtils（非 HTTP 部分）、StoragePaths、TradingCalendar
data/events/    AgentEvent、MetricEvent（若不放 app/web/event/）
data/DataModule.java   唯一装配点（不再注册路由）
```

- 依赖并集：freeway-commons/ioc/http/db + h2 + caffeine + pinyin4j + slf4j（无新增）。
- 已核查：四模块间**无同名类、无 resources 冲突**。
- 上层 pom 将 `data-store`/`data-client` 依赖替换为 `data` 一个。

### 3.3 统一 HTTP 层：app 模块内的单一 `web/` 层

不新建独立 web 模块（app 已是伞项目，handler 需要访问全部域，拆出去等于复制一份 app）。收敛为唯一入口：

```text
app/src/main/java/com/jujin/agent/web/
├── HttpModule.java          唯一 contribute(Route.class) 处（~100 条路由全部在此注册）
├── ApiSupport.java          统一参数解析/JSON 输出/错误响应（吸收 DataUtils 的 HTTP 部分 + AnalysisSerialization）
├── ApiException.java        业务异常(status, message) → 全局 ErrorHandler 统一映射
├── LlmGate.java             LLM 门控（见下）
├── handler/                 按域分文件，统一命名 *Handlers
└── event/                   SseBroadcaster、事件桥（从 AppModule 迁出）
```

配套动作：

1. **路由注册单点化**：`DataModule` 删 30 条路由、`AnalysisModule` 删 57 条路由；装配变为
   `FreewayApp.of(new AppModule(), new DbModule(), new DataModule(), new QuantModule(), new AnalystModule(), new HttpModule(), new FlowModule())`。
2. **LLM 门控单源**：首选框架 `HttpFilter` 实现 `LlmGateFilter`（路由只注册真实 handler，未配置 LLM 时白名单路径返回 503）；若 1.3.8 filter 不能短路，退化为 `LlmPaths` 常量集单源生成两份注册。
3. **错误处理统一**：删除各 handler 自带 `catch → e.getMessage()`；handler 只抛 `ApiException` 或让异常冒泡到全局 ErrorHandler（修复审计 E2）。
4. **Handler 全部类化**：消灭内联 lambda 路由，可注入可测试。
5. **数据模块去 HTTP 化**：`DataHandlers` 迁出后 data 不再 import `Route/HttpContext`。

### 3.4 诊断域：职责边界确认（不动，但要说清）

- `jujin-agent-analyst`（71 文件）已是干净的诊断域：引擎（AnalyseGraph）+ 7 分析师 + 辩论 + 记忆 + 报告生成（ReportGenerator）。不依赖 strategy/backtest。
- 诊断域的应用侧留在 app：`analysis/PortfolioService`（诊断决策 → 持仓，依赖 analyst）、`analysis/handler/*`（将来迁 `web/handler/`）。
- **命名对齐**：`BatchDiagnosisService`（quant 域）实为"批量量化评分 + 荐股"，合并入 quant 后建议改名 `BatchScoringService`——消除与诊断域的语义混淆（这是按职责解耦的实质收益）。
- **三个"策略/风格"概念厘清**（写入文档，代码不动）：
  - `StrategyDef`（quant 域）——评分策略定义（4 个）；
  - `TradingStrategy`（quant 域）——交易执行策略（4 个），与 StrategyDef 一一配对；
  - `InvestStyleProfile`（analyst 域）——投资画像（momentum/value/garp/quant），约束 PM 仓位上限。名字相近、职责不同，**不合并**。
- `app/profile/StyleBasedStockPicker`（画像选股器）：应用层轻量过滤（只依赖 data），不属于 quant 域，留在 app。

---

## 四、分步迁移计划

> 每步独立可提交、可回滚；端点路径全部不变，**前端与 CLI 零改动**。

| 步骤 | 内容 | 验证 |
|---|---|---|
| 0 | 基线：`mvn test` 全绿（已知 A6 挂测先对齐） | 全量测试通过 |
| 1 | **数据四合一**：`git mv` 目录归并 → 合并 pom（并集）→ 上层 pom 依赖替换 → 删 3 个旧模块目录 → 包内重排 | `mvn install -DskipTests` + 各模块测试 |
| 2 | **回测域合并**：strategy → `jujin-agent-quant`（或并入 backtest）：`git mv` 两个 src 树 → pom 并集（strategy 的 model/store/data → 仅 data）→ 处理 `AnalysisModule`/`AppModule` import → `BatchDiagnosisService` 改名 `BatchScoringService` → 可选建 `QuantModule` 装配点 | `mvn install` + strategy/backtest 全部测试（11 个） |
| 3 | **建 web/ 层**：`HttpModule` + `ApiSupport` + `ApiException`；3 处路由注册迁入（handler 类暂留原位） | 启动后端抽样端点 + 前端页面回归 |
| 4 | **handler 迁移**：`DataHandlers` → `web/handler/MarketHandlers`；`analysis/handler/*` 归并；lambda 路由类化；统一命名 | 同上 + CLI 抽查 |
| 5 | **门控与错误统一**：`LlmGate` 替换双份 503 注册；删各 handler 自带 catch；`ApiException` 全局映射 | 无 LLM key 启动行为一致；500 不再泄内部信息 |
| 6 | **AnalysisModule 瘦身**：只留 IoC 绑定 + 调度钩子；`AppModule` 的 SSE/事件桥迁 `web/event/`；`PrecomputedFactorStore.jdbcUrl` 双硬编码收敛到 IoC `appDir` | `mvn test` 全绿 |
| 7 | **文档对齐**：更新 CLAUDE.md 模块表/依赖链/API 速查、STORAGE.md、audit-report.md | 文档与代码一致 |

风险与注意：

- 步骤 1/2 已核查无同名类、无 resources 冲突；`DataModule` 的 import 需从两处 `com.jujin.agent.data.db.*` 归并清理。
- 步骤 3-4 期间路由与 handler 短暂跨模块引用（app → data 的 handler 类），无循环依赖风险（app 本就依赖 data）。
- 步骤 5 需先读 freeway `HttpFilter` 测试用例确认短路语义（CLAUDE.md 约定：实现前先读框架测试）。

---

## 五、收益与不做的事

**收益**：

- 模块边界 = 职责域 = 装配边界：数据域、回测域、诊断域、应用壳一一对应；依赖从 5 层降 3 层，模块从 9 降 4。
- 策略改动（因子 ↔ 交易规则联动）只在一个模块内发生；选股概念（全市场评分 + 回测标的池）归一处。
- 数据层改动只影响 1 个模块；HTTP 唯一入口、固定套路；门控单源；错误响应全局一致。
- 顺带修复审计 E2（错误泄漏）、配置漂移（jdbcUrl 双硬编码）、命名错位（BatchDiagnosisService → BatchScoringService）。

**不做的事**：

- 不新建独立 `web` Maven 模块（app 即伞项目，拆出收益为负）。
- 不合并 analyst 与 quant（互不依赖、领域差异大：LLM 诊断 vs 量化计算；保持两个独立域）。
- 不动 CLI 与前端（端点不变）；不引入新框架机制（仍用 Freeway 原生 Route/ModuleEx/RuntimeHook/HttpFilter）。

## 实施进度

- [x] **步骤 1（数据四合一）** — 2026-08 完成：87 个文件纯 `git mv` 归并进 `jujin-agent-data`（无同名类/资源冲突），pom 依赖并集，删除 data-model/store/client 三个模块，上层 4 个模块 pom 改为单一 `jujin-agent-data` 依赖；`mvn -o test-compile` 全绿；数据层测试 69/70 通过（唯一失败为 `MootdxClientTest` 连外网 TCP 数据源的环境性失败，与合并无关）。CLAUDE.md 模块表/依赖链/构建命令已同步。
- [x] **步骤 2（回测域合并）** — 2026-08 完成：strategy + backtest → `jujin-agent-quant`（66 main + 12 test 纯 `git mv`，包名重排为 `com.jujin.agent.quant[.backtest]`（2026-08 清理完成））；pom 依赖并集（仅依赖 data）；`BatchDiagnosisService` 改名 `BatchScoringService`（7 处引用同步，类注释修正为量化语义）；quant 测试 118/118 通过（含 MomentumStrategyTest 14/14，审计 A6 预判的挂测实际通过）+ data 69/69。
- [x] **步骤 3-5（统一 HTTP 层）** — 2026-08 完成：
  - 新建 `app/web/`：`HttpModule`（全仓唯一路由注册点，~100 条）、`ApiSupport`（参数解析，吸收 DataUtils 的 HTTP 部分）、`ApiException`（业务异常 → 全局 ErrorHandler 映射）、`LlmGate` + `LlmGateFilter`（框架 HttpFilter 短路，白名单 23 条路径，替换原双份 503 注册）、`event/SseBroadcaster`（bean 化）。
  - handler 全部迁入 `web/handler/`：`DataHandlers` → `MarketHandlers`（data 模块去 HTTP 化，可删 freeway-http 依赖）；analysis/handler 10 文件迁入（`AnalysisSystemHandlers` → `SystemHandlers`）；Chat/Profile/Metrics 迁入；3 个内联 lambda（SSE/scheduler×2）类化。
  - `DataModule`/`AnalysisModule`/`AppModule` 删除全部路由注册；AnalysisModule 瘦身为纯 IoC 绑定（LLM 绑定收进 `if(ready)`，`AnalysisHealthCheck`/`ScheduleManager` 常驻绑定）；`AgentApp` 装配加入 `web.HttpModule`。
  - 行为变更：无 key 时 `/api/scheduler` 从 404 → 200（调度器不依赖 LLM）；handler 500 响应统一 `{"error":"internal error"}` 不泄漏（修复审计 E2 的 MarketHandlers 部分）；`/api/profile` 等不变。
  - 验证：`mvn -o test-compile` 全绿；app 单元测试通过；**双场景启动冒烟**——有 key（真实诊断触发，装配/注入全通）与无 key（非 LLM 端点 200、LLM 白名单 23 条全部 503 统一文案、404 边界保持、SSE connected 事件正常）。
- [ ] 步骤 6（文档对齐 — CLAUDE.md 已同步模块表/装配/端点归属，STORAGE.md 与 audit-report.md 待跟进）

---

## 附录 A：数据层文件去向速查

| 现位置 | 去向 |
|---|---|
| `data-client/adapter/{TencentQuoteAdapter,SinaQuoteAdapter}` | `data/adapter/` |
| `data-store/adapter/{DbKLineAdapter,NewsCacheAdapter,FundamentalsCacheAdapter}` | `data/adapter/` |
| `data/InfowayClient.java` | `data/client/` |
| `data-model/{HttpGateway,HttpExecutor}.java` + `data/DefaultHttpGateway.java` | `data/http/` |
| `data-model/{AgentEvent,MetricEvent}.java` | `app/web/event/`（或 `data/events/`） |
| `data-model/DataUtils.java`（HTTP 部分） | `app/web/ApiSupport.java` |
| `data-model/DataUtils.java`（其余）+ `StoragePaths` + `TradingCalendar` | `data/utils/` |
| `data/handler/DataHandlers.java` | `app/web/handler/MarketHandlers.java` |
| `app/analysis/handler/*`（10 文件） | `app/web/handler/`（按域归并） |
| 纯 POJO / SPI | `data/model/`、`data/spi/`（原样） |

## 附录 B：回测域合并文件去向速查

| 现位置 | 去向（`jujin-agent-quant`，包 `com.jujin.agent.quant.*`） |
|---|---|
| `strategy/BatchScoreEngine`、`FactorEngine`、`Factor`、`StockFactors`、`StockScore`、`ScoreUtils`、`TimingScoreUtil`、`ValuationScoreUtil`、`PrecomputeGlobals` | `quant/score/`（评分引擎） |
| `strategy/{BatchDiagnosisService→BatchScoringService}`、`RecommendationService`、`SectorHeatService`、`FactorPrecomputeService`、`TechPrecomputeService` | `quant/service/` |
| `strategy/def/*`（4 个 StrategyDef） | `quant/def/` |
| `backtest/*`（引擎、市场数据访问、权重校准、PerformanceAnalyzer…） | `quant/backtest/` |
| `backtest/trade/*`（4 个 TradingStrategy + 支撑类） | `quant/trade/` |
