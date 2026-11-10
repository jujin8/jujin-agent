# 架构审计（2026-11-09）— 升级前的基线体检

> 目的：把当前实现作为**新迭代基线**之前，先回答"结构是否合理、是否自洽、离业界优秀实践差在哪"。
> 结论先行：**分层方向是对的，问题高度集中在两类**——
> ① 同一件事有多个入口/多套实现；② 失败被静默降级成"没有数据"。
> 这不是推倒重来，而是收口。每条都带证据（`路径:行号`）。

---

## 一、事实基线

### 1.1 模块与规模

| 模块 | main 文件 | main 行 | test 行 | 角色 |
|---|---|---|---|---|
| runtime | 17 | 1,398 | 824 | 核心契约（Ability/Tool/ApprovalPolicy/AgentLoop/AgentEvent） |
| data | 173 | 26,688 | 5,908 | 存储、数据源客户端、适配器、缓存、指标 |
| quant | 82 | 14,216 | 3,811 | 因子、策略、回测、预计算 |
| analyst | 82 | 11,698 | 2,202 | LLM 客户端、分析师、DAG 管线、记忆 |
| abilities | 25 | 4,934 | 2,342 | 能力（工具面） |
| harness | 7 | 843 | 1,284 | 会话/一轮执行/授权/能力池 |
| app | 60 | 8,085 | 3,205 | 组合根 + HTTP（118 路由）+ 调度 |
| cli | 7 | 1,240 | 394 | TUI（纯 HTTP 客户端） |
| **合计** | **453** | **69,102** | **19,970** | |

测试 **975 条**；三道构建期护栏：`check-retired.sh`（退场符号）、`check-deps.sh`（pom↔import）、`RouteGuardTest`（路由表）。

### 1.2 模块依赖（实际 import 计数）

| from\to | runtime | data | quant | analyst | abilities | harness | app |
|---|---|---|---|---|---|---|---|
| data | 3 | — | | | | | |
| quant | | **113** | — | | | | |
| analyst | 6 | **141** | | — | | | |
| abilities | 36 | 49 | 13 | 4 | — | | |
| harness | 9 | 6 | | | | — | |
| app | 3 | 71 | 51 | 29 | 5 | 4 | — |

方向正确：`runtime ← data ← quant/analyst ← abilities ← app`；cli 零耦合。
但**核心域直接依赖 data 的具体实现**：`KlineStore`（35 文件）、`FinDataStore`（15）、`StoragePaths`（46）。
端口（`MarketDataGateway`/`DiagnosisPort`/`SourceAdapter`）存在却常被绕过。

### 1.3 装配边界

8 个 Maven 模块只有 5 个 `ModuleEx`（`AppModule`/`AnalysisModule`/`DataModule`/`web.HttpModule`/框架模块）。
quant/analyst/abilities/harness **没有自己的装配点**，全部由 app 的 `AnalysisModule` 绑定。
组合根唯一（`AgentApp:100-106`）是优点；但"模块自己不知道自己怎么装配"意味着新增模块必须改 app。

---

## 二、一致性问题（同一件事有几个入口）

> 这是本次审计的主线：**架构缺陷几乎都表现为"多套实现"**，而不是分层错误。

### P0-1 工具循环有两套

- 正常路径：`AgentTurn.body` → `AbilityCatalog.registryFor` → `AgentLoop`（`harness/agent/AgentTurn.java:127-170`）
- 诊断路径：`ResearchManager` **自建** `ToolRegistry` + 第二个 `AgentLoop` + 另一份审批常量（`analyst/manager/ResearchManager.java:65,154-196,328-330`）
- 同一 DAG 内部，manager 节点里还套了一个 loop（`:328`）
- 后果：新增工具/改审批要改 4 处；该路径无会话事件、无停止语义（进度走 `DiagnosisEvent`）

### P0-2 会话事件 seq 由多个 recorder 各自持有

- `SessionRecorder` 构造时快照 `lastEvent.seq`（`data/session/SessionRecorder.java:52-54`）
- 同步：TurnRunner 的 recorder 写进度；结束时 `ChatHandlers` **另建** recorder 写 user/assistant（`web/handler/ChatHandlers.java:95-96`）
- 异步：先建 recorder 写 user（`:142`），异步线程内再建一个，末尾用旧 recorder 写 assistant（`:158`）
- 后果：**同会话 seq 重复**；SSE `after=seq` 续传永久漏事件

### P0-3 失败被降级成"正常结束"

- `AgentTurn` 对 `stop=MODEL_ERROR/MAX_TURNS` 只 warn，仍返回正常结果（`harness/agent/AgentTurn.java:165-170`）
- `TurnRunner.Result.ok()` 只看异常（`TurnRunner.java:43-47`）；`AsyncTurns` 只 warn（`AsyncTurns.java:86-87`）
- 同步聊天 `text()==null` → `Map.of("text", null)` 直接 NPE（`ChatHandlers.java:89-98`）
- 后果：定时任务/异步聊天**静默失败**，用户以为跑过

### P1-1 取消有三套，循环层不检查

`TurnRunner.cancelFlags`（`:87,160-166`）、`AsyncTurns.interrupt`（`:102-106`，无条件返回 true）、`AbilityContext.isCancelled`（`runtime/AbilityContext.java:73`）；
**`AgentLoop` 里没有任何取消检查**——取消只在工具内部生效。

### P1-2 审批默认 fail-open

`AgentLoop`/`AgentTurn` 构造器默认 `ApprovalPolicy.permissive()`（`runtime/AgentLoop.java:60,70`、`harness/agent/AgentTurn.java:45,60`）。
新增入口若忘了收紧，写操作直接放行。当前 32 个工具都显式声明了 sensitivity，但 `Tool.sensitivity()` 默认 `READ`（=免审批）仍是反直觉的默认值。

### P1-3 HTTP 传输三条半路径

`HttpGateway` 14 文件 / `HttpExecutor` 19 文件 / raw `HttpClient` 8 文件（含 `InfowayClient` 自持）；
30+ 处 per-call `.timeout()` 反向覆盖统一策略；新增数据源要同时改 client + adapter + `AdapterWiring` + `ChannelPolicies`，漏配规则静默落默认 50 req/s。

### P1-4 "唯一数据入口"是纸面上的

`MarketDataGateway` 注释自称"消费端唯一数据入口"（`data/MarketDataGateway.java:9-12`），真实消费者只有 `DataAssembler` + 2 个 adapter；
**27 个 handler 里 17 个直接注入 store**（`DiagnosisStoreV2` 16 次、`WatchlistStore` 10 次…）。
实际存在 **4 条读取入口**：`MarketDataGateway` / `TopicDataResolver` / 各 `*Store` 直连 / `DbKLineAdapter`；
且只有 `TopicDataResolver` 做了 asOf 防泄漏（`store/TopicDataResolver.java:216-219`），其它入口语义不一致。

### P1-5 配额与重试散落三处

轮数预算：`AgentLoop`（12/8，`AgentLoop.java:47-50`）、`ResearchManager`（4/8，`ResearchManager.java:53-56`）、追问 3 次；
重试三层：`LlmClientDefault:234-278`（空内容/截断）、`AnalystBase:302`、`ResearchManager:342`（兜底重问）；
校验只有 DAG 有（`GraphSetup:122`、`DiagnosisInterceptor:55`），agent 侧无等价物。

### P1-6 配置与线程所有权分散

- 配置：`SymbolSource` 69 处（正确） vs `System.getProperty` 15 + `System.getenv` 7（旁路）
- 全局可变静态：`PipelineContract.mode`、`LlmGate` 4 个 volatile、`StoragePaths` 三个根
- 线程：**43 处** `Executors./Thread.of*`；`AsyncTurns.shutdown` 全项目无调用点；单线程心跳池被所有会话共享

---

## 三、数据层

### 好的部分

- 库白名单 + **DDL 唯一来源** `db/schema/<db>/V<n>__init.sql` + 独立迁移账本 `_migrations_public`（`db/PublicDatabases.java:113,164`）
- 每张表有明确写者（bars/adj → `QuoteBars`；fin_data → `FinDataStore`；factor 两表 → `PrecomputedFactorStore`；账户 7 表 → 三个 store）

### P0-4 读失败静默成"无数据"

- `AdjFactorStore:258-260` 空列表 → `factorAt` 兜底 1.0 → `KlineStore:146-150` **静默按未复权价**返回
- `QuoteBars.queryDay:260-262` 部分结果 → `MarketDailyStore:227` 当成"该日无行情"
- `PrecomputedFactorStore:216/249/281` debug + `Map.of()` → 回测把"读失败"当"无因子"
- 同类：`PayloadStore:151`、`SectorCache:160`、`AttributionStore:744`、`MarketDataGatewayImpl:164-169`
- 全模块 346 个 catch，72 只 `debug`，约 59 处直接返回空/null

### P1-7 同名双实现

| 概念 | 实现 A | 实现 B |
|---|---|---|
| 复权因子 | DB（`AdjFactorStore(QuoteBars)`） | 文件（`AdjFactorStore(Path)`，`@Deprecated` 但被大量测试使用） |
| K 线采集 | `DataCollector` | `DataBackfillService`（都写 bars） |
| Agent 事件 | `data/AgentEvent.java` | `runtime/AgentEvent.java` |
| 新鲜度枚举 | `data/Freshness.java:17` | `data/spi/DataSpec.java:23` |
| 板块 | `SectorCache` / `SectorCollector` / `SectorDerivedService` / `SectorAccelerationService` / `SectorRSService` | — |

### P1-8 schema 所有权残留

`app_meta` 两处 DDL（`StoreFormat:142` 无调用方）、`sector_heat` 建表但无写者、`factor_count`/`caliber` 列从不写入、
运行时两类 `ALTER`（`ScheduleStore:133`、`AttributionStore:228`）、**账户库没有迁移账本**（DDL 全在 Java 字符串里）。

### 分层方向问题

`data` 依赖 `runtime` 仅 3 处（会话事件协议，`session/SessionRecorder.java:3-4`）。
但"会话事件流"属于运行时，寄居在 data 里导致 **data 依赖上层**，分层方向反了。

---

## 四、量化与诊断域

### 4.1 两套执行模型：并存合理，编排重复

DAG（固定 39 节点）与工具循环（开放任务）**并存是对的**——业界 Agent 框架（LangGraph 等）同样区分"确定性图 + 工具循环"，
而且 DAG 通过 `DiagnosisPort` 被 agent 当工具调用（`abilities/diagnosis/DiagnosisAbility.java:47`）。
重复的是**编排语义**：轮数预算、重试、校验各写各的（见 P1-5）。

### P1-9 quant 包内已成环（**已于 2026-11-09 修复**，见 refactor-state C10/C12）

- `strategy → backtest.trade`（`StrategyPlugin.java:5`）与 `backtest → strategy`（`BacktestJobService.java:5`）互指
- `precompute → backtest.UniverseFilter`（`FactorPrecomputeService.java:17`）
- 根包反向依赖 strategy（`BatchScoringService.java:4-5`、`StockScore.java:3`）
- 建议：`TradingStrategy/StrategyParams` 上提为中立契约、`UniverseFilter` 独立成包 → 解环，不必拆 Maven 模块

### P1-10 两个"回测"同名不同口径

`quant.backtest.BacktestEngine`（规则回测）与 `analyst.DiagnosisReplayService`（逐日跑 LLM DAG，`temperature=0.3`，`LlmClientDefault:508`）
都叫"回测"，但胜率/结论不可比、不可审计。名字与目录要分开，LLM 重放必须显式标注并锁定采样参数。

### P1-11 analyst 直连 data 的 5 张表

141 处 import 里多数是值类型/端口，但 **9 个文件直连 `data.db` 具体表**（`DataAssembler:6`、`AnalystBase:10`、`AnalystFundamentals:10`、`DiagnosisFreshness:4-7`、`DiagnosisReplayService:9-11`）。
换数据实现要同时改 9 处并重建表；回测路径还绕过 `TopicDataResolver` 直查 K 线（`DataAssembler:66`）。

### P2 LLM 层

`LlmClient` 接口 75 行（3 个方法）；`LlmClientDefault` 597 行把**传输 + SSE 解析 + 重试 + 备份网关 + 全局信号量 + JSON 修复**揉在一起。
三档（fast/deep/thinking）是同实现三个子类，仅参数不同；消费方硬编码 `@Inject("deep")` 等。

### 确定性结论（对基线最重要）

- 规则回测主链大体可复现（稳定排序 `ScoringSignalProvider:493-496`、LinkedHashMap 持仓、写盘前排序）
- **真实风险**：H2 缺因子时的实时补算（代码自述两次跑结果不同，`ScoringSignalProvider:575-604`）；评分缓存指纹含库文件 mtime（跨机必变，当前生产未启用）
- 不影响指标：runId/序列化时间、缓存清理用的 `LocalDate.now`、基准加载上界

---

## 五、API 与集成

- 118 条路由全在一个文件（`web/HttpModule.java`）；`GET /api/alerts/remove` 是**变更操作**（`MarketHandlers:52-59`），违反 REST 语义，有被预取/爬虫误删的实际风险
- 静态路径与模板同段（`/api/analysis/history` vs `/api/analysis/{code}`）依赖精确匹配兜底——我们刚在 `LlmGate` 里补过这类洞
- 前端仅 18 个源文件、调 24 个接口；**没有 OpenAPI 契约**，也没有生成式客户端 → 路由改动靠人肉对齐
- 27 个 handler 只有 4 个行为测试（路由表有 `RouteGuardTest` 兜底）

---

## 六、与业界实践对照

| 实践 | 现状 | 判断 |
|---|---|---|
| 模块化单体 + 构建期边界检查（ArchUnit/Spring Modulith） | 三道 shell/测试护栏 | **优于多数项目**，但只到"模块"粒度，包级不设防 |
| 端口-适配器（hexagonal） | `DiagnosisPort`/`MarketDataGateway`/`SourceAdapter` 存在但被绕过 | 半成品 |
| 单一组合根 | `AgentApp:100-106` | ✅ |
| 事件溯源 + 单调 seq 续传 | `SessionHub` 设计正确 | 实现有 seq 多源缺陷 |
| 图 + 工具循环并存 | DAG(Flow) + AgentLoop，DAG 作为工具 | ✅ 与主流 Agent 框架一致 |
| 结构化停止原因/取消令牌 | 缺失（stop 不传播、取消只在工具层） | ❌ 与主流做法差距最大的一处 |
| 配置 12-factor | SymbolSource 级联 | 基本达标，22 处旁路 |
| schema 迁移即代码 | `db/schema` + 账本 | ✅，账户库例外 |
| 数据读取语义（empty vs failed） | 混为一谈 | ❌ 最大风险点之一 |

---

## 七、目标结构与改造路线

### 目标（不推倒重来，只做收口）

```
runtime（契约层）
  Ability/Tool/ApprovalPolicy/AgentLoop/AgentEvent/StopReason/CancelToken
  + 端口：DataPort、LlmPort、SessionPort、StoragePort
        ↑ 只依赖契约
quant（因子/策略/回测）   analyst（LLM 分析师/DAG）
        ↑ 实现端口
data（SQLite 存储 + 数据源客户端）     analyst-llm（HTTP 适配器）
        ↑
harness（一轮执行：唯一 turn 工厂 + 唯一 seq 分配器 + 统一取消/停止原因）
        ↑
app（组合根：wiring + HTTP + 调度；每个模块自带 *Wiring）
```

### 分阶段（每阶段都可独立验收）

**A. 一致性收口（1–2 天，风险低、收益最大）**
1. 会话事件 seq 归会话所有（单分配器），recorder 只写盘+广播；补一条"并发写不重号"测试
2. 停止原因全链路传播：`AgentTurn → TurnRunner → AsyncTurns → HTTP`，失败落 `failed` 事件；修 null text NPE
3. 单一 turn 工厂：`ResearchManager` 只保留领域逻辑，循环/审批/事件交回 `AgentLoop`
4. 取消改为一个 `CancelToken`，`AgentLoop` 每轮检查
5. ~~`Tool.sensitivity()` 默认改 `WRITE`（fail-closed）；`/api/alerts/remove` 改 DELETE~~ ✅ 已完成

**B. 数据语义与端口（3–5 天）**
6. Store 读失败抛类型化异常（`ReadFailed`），与"空结果"分开；接入 `DataL0Check` 告警
7. 读取入口收敛为一个（推荐 `TopicDataResolver` 承担 asOf/防泄漏），删 `MarketDataGateway`/直连 store 的并行路径
8. 删双实现：`AdjFactorStore` 文件模式、`DbKLineAdapter` 与 `KlineStore` 的重复读、两套 `AgentEvent`
9. 账户库纳入 `db/schema` + 迁移账本，运行时 `ALTER` 归零

**C. 边界与契约（1 周）**
10. quant 解环：中立契约上提、`UniverseFilter` 独立包
11. 端口化：quant/analyst 不再 import `data.db`；`DiagnosisReplayService` 更名并隔离
12. 包级边界检查进构建（ArchUnit 或扩展现有脚本）
13. 从路由表生成 OpenAPI；前端/CLI 用生成客户端

**D. 可靠性**
14. 回测可复现性：实时补算的差异显式化（记录"本日用了补算"），把 `ScoringSignalProvider` 的两条路径合一
15. 统一线程/调度所有权（一个 `ExecutorRegistry`），`AsyncTurns.shutdown` 接上

### 明确不建议动

- ❌ 拆微服务（单人单机、SQLite 文件库，拆了只增加部署成本）
- ❌ 重写因子/回测算法（金样本 41 个因子值 + 975 测试是资产）
- ❌ 换掉 freeway 框架（IoC/HTTP/Flow/DB 已被深度利用，替换收益远小于成本）
- ❌ 删掉三道 shell 护栏与金样本测试（这是本项目最值得保留的部分）
