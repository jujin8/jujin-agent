# Handoff — jujin-agent Session #5

> 写给下一个没有任何上下文的会话。

---

## 当前状态总览

**jujin-agent v0.0.12 + Freeway 1.3.6-SNAPSHOT**。71 源文件编译通过，93+56 测试全绿。

### 核心架构变化（Session #4–#5）

```
原始:  AnalyseGraph (830行) = DAG设置 + 7个节点实现 + 反射 + 结果组装 + 编排
现在:  AnalyseGraph (193行) = DiagnosisEngine 接口 + runGraph 编排
       ├── GraphSetup (164行)       DAG构建 + 引擎初始化 + 全部 marker 注册
       ├── PlanMaker (65行)         core:plan
       ├── TradePlanner (43行)      core:trader
       ├── PmDecider (74行)         core:pm
       ├── DataAssembler (88行)     core:collect
       ├── QualityGuard (84行)      core:quality_gate
       ├── ResultAssembler (104行)  结果组装（纯函数）
       ├── ReflectionEngine (136行)  记忆反射
       ├── LlmNodeRunner (60行)     LLM调用共享工具
       ├── PipelineContract (472行)  两层契约校验
       └── contract/ (16文件, 757行)  8对 Input/Output typed wrapper

### 本次会话全量改进清单

```
Phase 1 — 测试覆盖 (88→93 tests)
  ✅ PortfolioManager   29 tests   ✅ BacktestEngine    9 tests
  ✅ FillModel          10 tests   ✅ MarketDataAccess  8 tests
  ✅ ScoringSignalProvider 4 tests ✅ Value/Momentum/GARP 23 tests
  ✅ MultiStrategyTest  5 tests

Phase 2 — 基础设施修复
  ✅ 涨跌停按板块区分 (主板±10%/创业板±20%/科创板±20%/北交所±30%)
  ✅ Alpha β 实际计算 (Cov/var 替代硬编码 0.8)
  ✅ 缺失预计算数据友好报错 (含命令提示)
  ✅ 费用模型加最低佣金 (A 股 5 元兜底)

Phase 3 — 功能增强
  ✅ FillModel VWAP/TWAP (OHLC/4 和 (O+C)/2)
  ✅ Position.tradingDayCount() 交易日计数
  ✅ ScoringSignalProvider 评分缓存持久化 → outputs/batch/{date}/scores.jsonl

Phase 4 — 设计改进
  ✅ FeeModel 策略化 (接口 + aShare/zero/fromConfig)
  ✅ SectorResolver 接口化 (替代 Function<String, List<String>>)
  ✅ StrategyParams 分组 (SizingParams/ExitParams/ValueAddParams/GarpTimeParams/MomentumParams)
  ✅ PortfolioManager 接口提取 (PortfolioManager 接口 + PortfolioManagerImpl 实现)
  ✅ PortfolioManager 快照/回滚 (Snapshot record + snapshot()/restore())
  ✅ MarketSnapshot 紧凑构造器防御 (Map.copyOf + null 回退)
  ✅ ProgressTracker 接口化 (ConcurrentHashMap 实现, 静态兼容)
  ✅ 评分流水线重构 (qualityGateOk 拆 5 方法, Q record 提升, computeScoresAsOf 精简)

Phase 5 — 审计修复
  ✅ 异常吞噬修复 (3 处加 LOG.warn)
  ✅ 线程安全 (scoreCache/entryMomentum volatile+CHM)
  ✅ findScore 性能 (三策略 scoreMap O(1) 查表, 删除死 findScore)
  ✅ TimingPolicy 数组防御拷贝
  ✅ BacktestEngine 进度跟踪解耦 (hasActive())

Phase 6 — 死代码 & 文件系统清理
  ✅ 删除: StrategyParamsLoader, TechScoreUtil, TimeUtils, DataUnavailableException (4 类)
  ✅ 删除: round4, EQUAL_WEIGHT_ENABLED (死方法/常量)
  ✅ 删除: findScore×3, findRank×1, shouldEnter, getSectorBoost (死方法)
  ✅ 删除: ScoreUtils.scoreFundamental + extractDouble + scoreLiquidity + avgVolume
  ✅ 清理 8 个未使用 import

Phase 7 — 策略改进
  ✅ 动量策略 TimingPolicy 接入 (trendRegime 二进制→四档灰度)
  ✅ 动量弃用旧版择时代码 (删除 setThresholds/_legacyTiming/timingTargetCount)
  ✅ GARP 出入场闸门加缓冲 (scoreFloor 35→25)
  ✅ 动量 entryMomentum 卖出清理
  ✅ 动量确认期改交易日 (countTradingDays)
  ✅ GARP 时间止损改交易日
  ✅ 动量加技术指标 (MACD+RSI+KDJ 15%) + MOMENTUM_ACCEL 恢复 5%
  ✅ findRank 预构建 rankMap O(1)

Phase 8 — 多策略编排
  ✅ MultiStrategyConfig (保守5:3:2 / 平衡3:5:2 / 激进3:3:4)
  ✅ MultiStrategySignalProvider (资金分配+订单合并+卖出去重)
  ✅ ScoringSignalProvider.getScores() 公开方法

Phase 9 — 因子改进
  ✅ Factor.Category 枚举分组 (10 类)
  ✅ DIVIDEND/FLOW 注释修正
  ✅ H2_QUOTA Semaphore(2)→Math.max(2, processors)
  ✅ 动量因子 8→12 个 (+MACD/RSI/KDJ)

Phase 10 — 诊断引擎改进
  ✅ AnalystBase 并发 (volatile)
  ✅ callLlmNode 辅助 (makePlan/trade/finalDecide 缩减 60-67%)
  ✅ generateReflection 整体提取到 DiagnosisPrompts
  ✅ AnalyseGraph 927→830 行
  ✅ callLlmNode 错误路径修复 (KEY.error("plan/trader/pm"))
  ✅ ERROR_PM/PLAN/TRADER/QUALITY_FLAGS 删除
  ✅ PipelineContract 管线契约校验

Phase 11 — Freeway 框架审计
  ✅ PortfolioManager 接口提取
  ✅ DataService 接口提取 (DataService 接口 → DataServiceImpl)
  ✅ DiagnosisEngine 接口提取 (AnalyseGraph 实现)
  ✅ HealthCheck 绑定修正 (contribute→bind.primary)
  ✅ FlowDriver 移除 (FlowModule 默认驱动)
  ✅ MetricsCollector 解绑
  ✅ ScheduleManager IoC 注入
  ✅ Scheduler 独立模块 (jujin-agent-scheduler)
  ✅ TickFlowClient @Value 注入
  ✅ AgentException/DiagnosisException/LlmException 领域异常层次

Phase 12 — 并发控制
  ✅ BacktestEngine.hasActive() 检查
  ✅ AnalysisModule 批处理互斥 (batch 跳过+409 Conflict)
```

---

## 关键文件

| 文件 | 用途 |
|---|---|
| `CLAUDE.md` | 项目指南 |
| `HANDOFF.md` | 本文件 |
| `PipelineContract.java` | 管线数据契约 (produced/consumed/validate) |
| `MultiStrategyConfig.java` | 多策略配比预设 |
| `FeeModel.java` / `FillModel.java` | 费用/成交策略接口 |
| `UniverseFilter.java` | 选股过滤接口 + DefaultFilter |
| `DiagnosisPrompts.java` | 4 个 LLM prompt 模板 + reflection |

## 回测引擎核心接口

```
SignalProvider → evaluate() → List<Order>
  ├── ScoringSignalProvider (单策略, 因子评分驱动)
  └── MultiStrategySignalProvider (多策略, 资金分配+订单合并)

PortfolioManager (接口)
  └── PortfolioManagerImpl → apply/revalue/snapshot/restore

FeeModel → calc(amount, isBuy)
  ├── aShare(commission, stampTax, slippage, minCommission)
  └── zero()

FillModel → fillPrice(code, date, market, access)
  ├── nextOpen() / sameDayClose()
  ├── vwap()  → (O+H+L+C)/4
  └── twap()  → (O+C)/2
```

## 策略参数速查

| 维度 | 价值 | GARP | 动量 |
|------|:---:|:----:|:----:|
| 持仓上限 | 5只×20% | 8只×15% | 5只×25% |
| 现金缓冲 | 15% | 5% | 0% |
| 入场门控 | value≥55 + fund≥40 + val≥55 | garp≥35 | momentum≥58 |
| 出场 | 止盈+50%, 估值泡沫, 基本面恶化 | 止盈+30%, 时间止损, 评分跌破25 | 止损-10%, 止盈+25%, 信号反转, 排名坠落 |
| 择时 | CONTRARIAN (深熊开仓) | NEUTRAL (永不空仓) | TREND_AWARE (四档灰度) |
| 多策略配比 | 保守50%, 平衡30%, 激进30% | 保守30%, 平衡50%, 激进30% | 保守20%, 平衡20%, 激进40% |

## 多策略使用

```bash
fa backtest --strategy multi --style conservative --from 2025-01 --to 2025-06
fa backtest --strategy multi --style balanced    --from 2025-01 --to 2025-06
fa backtest --strategy multi --style aggressive  --from 2025-01 --to 2025-06
```

## 架构决策记录

1. **不碰策略约定**: 所有基础设施/因子/引擎改动不影响三种策略的核心逻辑风格
2. **交易日历统一**: 所有策略时间计算改为 TradingCalendar.countTradingDays()
3. **接口提取原则**: 不因"改动面大"而放弃好设计——PortfolioManager/DataService/DiagnosisEngine 三个核心接口已完成
4. **AnalyseGraph 拆分完成**: 830→193 行（-77%）。5 个 DAG 活动节点提取为独立类 + GraphSetup + ResultAssembler + ReflectionEngine + LlmNodeRunner。已不存在 60 个 KEY 常量耦合问题
5. **PipelineContract 两层**: 第一层（启动时拓扑校验）→ 第二层（运行时 `validateNode` + `DiagnosisInterceptor` 集成）。`nodeContract(marker)` 支持动态辩论/风险节点推导
6. **渐进式强类型包装**: 16 个 contract Input/Output 类覆盖全部 8 个核心节点。改变 KEY 只影响对应 wrapper，不影响无关节点

## 运行命令

```bash
mvn -Dmaven.repo.local=.m2-all -Dgpg.skip=true test -pl jujin-agent-backtest  # 93 tests
mvn -Dmaven.repo.local=.m2-all -Dgpg.skip=true compile -pl jujin-agent-app -am # 全量编译
mvn -Dmaven.repo.local=.m2-all -Dgpg.skip=true install -DskipTests              # 安装全部
```

**注意**: `.m2` 仓库只读，使用项目内 `.m2-all` 快照仓库。

---

## Session #4 (2026-07-26) — 接手上轮，修复 & 提交

**变更：** 接手上轮还未结束的会话，完成以下收尾工作：

### 修复
| # | 问题 | 文件 | 修复 |
|---|------|------|------|
| 1 | `var marketData = new ...KlineMarketDataAccess().preloadRange()` | `AnalysisBatchHandlers.java:431` | `preloadRange()` 返回 `void` → 拆分为两行 |
| 2 | `resultStore.save(runId, result)` 签名不匹配 | `AnalysisBatchHandlers.java:435` | 改用已有的 `saveResult()` 辅助方法 |

### 验证
- ✅ 全量 11 模块编译通过（含新 `jujin-agent-scheduler` 模块）
- ✅ 93 回测测试、56 app 测试、9 data-client 测试全部通过
- ✅ 接口提取一致性：`AnalyseGraph implements DiagnosisEngine`、`DataService → DataServiceImpl`
- ⚠️ `MootdxClientTest` 失败（通达信外部数据源暂不可用 — 已知瞬态问题）

### 提交
- Commit `a7aa459` — 67 files, 3916 insertions, 1308 deletions
- 包含 Phase 1-12 全部重构（HANDOFF.md Session #3 内容）
- `.gitignore` 新增 `.m2-all/`、`.m2-local/`、`.reasonix/`、`reasonix.toml`

---

## Session #4b (2026-07-26) — PipelineContract 第二层

**变更：** PipelineContract 从第一层（启动时静态校验）升级到第二层（运行时节点级契约校验）。

### 核心改动

| 方法 | 说明 |
|------|------|
| `produced()` | 补全全部 30 个活跃节点，使用 `AnalystRegistry.ALL` 动态构建 8 分析师条目 |
| `consumed()` | 补全全部节点读取（含 `NEUTRAL_*`/`OBSERVER_*`/`CATALYST_*`/`STRUCTURED_FINANCIALS`） |
| `nodeContract(marker)` | 统一入口——静态查表 + 辩论(`bull_N`/`bear_N`)动态推导 + 风险(`risk_agg_N`/`con_N`/`neu_N`)动态推导 |
| `validateNode(ctx, marker)` | 运行时校验 produced keys 是否写入（非 null）和 consumed keys 是否可用 |
| `activeMarkers(Graph)` | 从 DAG JSON `!markerName` 自动提取活跃标记 |
| `setMode(Mode)` | 三种模式：`QUIET`/`WARN`(默认)/`ERROR` |
| `isStructural(Node)` | 判断结构性/路由节点 |

### 集成
- `DiagnosisInterceptor.onNodeEnd()` 在节点完成后自动调用 `PipelineContract.validateNode(ctx, marker)`（第116行）
- `AnalyseGraph.ensureEngineReady()` 仍调用 `validate(Set)` 做启动时校验

### 动态节点推导

| 节点模式 | marker 示例 | 推导逻辑 |
|----------|-------------|----------|
| 辩论 | `debate:bull_0` | → side=bull, round=0 → produces `bull_0_argument`/conviction/confidence/sentiment/summary, consumes thesis + 上轮对方产出 |
| 风险 | `risk:agg_0` | → stance=aggressive, round=0 → produces `risk_aggressive_0_argument`/position/confidence/sentiment/summary, consumes plan/trader + 前轮其他 stance |

### 验证
- ✅ 全量 11 模块编译通过
- ✅ 93 回测测试 + 56 app 测试全部通过

---

## Session #4c (2026-07-26) — 渐进式强类型包装试点 `core:plan`

**变更：** 按照 HANDOFF.md 决策 #3（接口提取原则）的延续，为 `core:plan` 节点创建类型安全的 FlowContext 包装器，消除 `makePlan()` 方法中所有对 `ctx.put()`/`ctx.getAs()` 的直接调用。

### 新增文件

| 文件 | 包 | 职责 |
|------|---|------|
| `PlanInput.java` | `analyst.contract` | `makePlan` 的读契约——仅声明它真正需要的 KEY：`market()`、`styleCtx()`、`technicalSummary()`、`quotePe()`/`quotePeTtm()`/`quotePb()`、`thesis()`、`debateArgument(side, round)`、`buildContext(debateRounds, riskRounds)` |
| `PlanOutput.java` | `analyst.contract` | `makePlan` 的写契约——`commit(ctx, PlanResult)` 结构化写入 + `commitError(ctx, msg)` LLM 回退。`PlanResult` record 与 `commit()` 保持同步 |

### 重构效果

| 指标 | 前 | 后 |
|------|:--:|:--:|
| `makePlan()` 行数 | 22 | 13 |
| 直调 `ctx.put(KEY.xxx)` | 8 处 | **0**（全部经 `PlanOutput.commit()`） |
| 直调 `ctx.getAs(KEY.xxx)` | 2 处 | **0**（全部经 `PlanInput` accessor） |
| `buildPlanContext()` | 36 行（在 AnalyseGraph） | **删除**（迁入 `PlanInput.buildContext()`） |

### 设计原则（后续节点遵循）
1. **Input 类** — `private final FlowContext raw` + 类型安全 accessor + 可选组合方法
2. **Output 类** — 静态 `commit(ctx, Result)` + `commitError(ctx, msg)`，`Result` record 同文件
3. **提取时机** — 节点被提取到独立类时 Input/Output 一并迁移
4. **不提前全改** — 只为正在处理的节点创建包装

### 验证
- ✅ 全量 11 模块编译通过
- ✅ 93 回测测试 + 56 app 测试全部通过
- Commit `e9df61d`

---

## Session #5 (2026-07-26) — AnalyseGraph 结构提取 + 审计打磨

### 完整提取清单

| 阶段 | 提取内容 | 新增类 | AnalyseGraph 行数 |
|------|---------|--------|:------:|
| typed wrapper | 8 Input + 8 Output 类型安全包装 | contract/* (16 文件) | 741 |
| DAG 节点 | PlanMaker, TradePlanner, PmDecider, DataAssembler, QualityGuard | 5 类 | 620 |
| 共享工具 | LlmNodeRunner (callLlmNode 替代) | 1 类 | 572 |
| 记忆反射 | ReflectionEngine (resolvePending/fetchPrice/generateReflection) | 1 类 | 495 |
| DAG 装配 | GraphSetup (buildGraph/ensureReady/registerMarkers + 20+ 组件) | 1 类 | 390 |
| 结果组装 | ResultAssembler (buildResult/buildDebateText/buildRiskSummary) | 1 类 | 278 |
| 死字段清理 | 6 个注入字段移除 (deepLlm/thinkingLlm/klineRepo/store/dataService/fastLlm) | — | 193 |
| **最终** | | **10 新类 + 16 contract** | **193 (-77%)** |

### 死字段去向

| 字段 | 原用途 | 迁入 |
|------|--------|------|
| `deepLlm` | makePlan | PlanMaker + 已在 ResearchManager/DebateNeutral/Observer/CatalystHunter 中 |
| `fastLlm` | trade + generateReflection | TradePlanner + ReflectionEngine + 7 分析师 + AssumptionExtractor + DebateBullBear/Risk |
| `thinkingLlm` | finalDecide | PmDecider |
| `klineRepo` | collectData + fetchPrice | DataAssembler + ReflectionEngine |
| `dataService` | collectData | DataAssembler |
| `store` | collectData | DataAssembler |

### 结构修复

| 问题 | 修复 |
|------|------|
| QualityGateService 1:1 委托 | 合并到 QualityGuard，删除 QualityGateService |
| dataFeed/TencentQuoteClient 死引用 | 从 AnalyseGraph 删除 |
| contract 包循环依赖 debate 子包 | PlanInput.buildContext() 不再引 DebateNeutral/Observer/CatalystHunter |
| 7 分析师注册 7 行重复 | 改为 analystMap + AnalystRegistry.ALL 循环 |
| ManagerInput 不完整（4 ctx.getAs 绕过） | 补全 qualityFailures/structuredFinancials/styleCtx |
| isStructural 重复定义 | DiagnosisInterceptor 委托 PipelineContract.isStructural() |
| PlanMaker 死字段 riskRounds | 删除 |
| PipelineContract.activeMarkers(Graph) 死方法 | 删除 |

### 审计打磨

| 类别 | 数量 |
|------|:--:|
| 死字段/死方法 | 8 |
| 死 import | 20+ |
| 过期 Javadoc | 8 处 |
| 方法重排 | AnalyseGraph 全文 |

### 最终 AnalyseGraph 结构

```
AnalyseGraph (193 行)
├── 字段 × 7 — investStyle, memory, eventBus, graphSetup, resultAssembler,
│               engine, reflectionEngine
├── DiagnosisEngine 接口 (~80 行) — diagnose × 7, diagnoseLight × 4, diagnoseWithDate
├── Reflection 委托 (~8 行) — resolvePending × 2, resolveAllPending
└── runGraph (~70 行) — 上下文设置 → ensureReady → eval → 事件 → memory → 结果
```

---

## Session #6 (2026-07-26) — 死代码清理 + CLI 废弃

### 清理内容

| 类别 | 文件 | 删除内容 | 原因 |
|------|------|---------|------|
| 死 handler | `AnalysisBatchHandlers.java` | `BatchCalibrate` (15行) | 从未在 AnalysisModule 注册路由，且返回 400 "calibration deprecated" |
| 死 handler | `AnalysisBatchHandlers.java` | `PrecomputeRun` (43行) | 从未注册路由，功能已拆分为 `PrecomputeFactor` + `PrecomputeTech` |
| 重复 import | `AnalysisBatchHandlers.java` | `ScoringSignalProvider` 重复 | 两行相同 import |
| CLI 废弃 | `Fa.java` | `fa calibrate` 命令 | 改废弃提示（参数 hidden=true），指向 `fa weights` 替代方案 |

### 验证
- ✅ 全量 11 模块编译通过
- ✅ 93 回测测试 + 56 app 测试全部通过
- ✅ 所有 18 个 `AnalysisBatchHandlers` handler 均在 AnalysisModule 有对应路由注册
- ✅ 无其他未注册的死 handler

### 改动量
- 2 文件，净减 74 行（新增 11 行，删除 85 行）

---

## Session #7 (2026-07-26) — 架构审计 + 6 项修复

基于上一轮全面的架构审计（10 模块、Freeway IoC、DAG 架构、代码异味、安全），修复了 6 个高/中优先级问题：

### 🔴 高优先级修复

**1. data-store → data-client 横向依赖消除**
- 将 3 个纯数据 record（`Announcement`/`FinIndicator`/`NewsArticle`）从 data-client 提取到 `data-model/model/`
- 更新 data-store 的 3 个 cache 类 + data-client 的 3 个 client 类 + SearchRouter 的引用
- 删除 `jujin-agent-data-store/pom.xml` 中对 data-client 的依赖
- 依赖链恢复为 `model ← store` 和 `model ← client`（兄弟模块互不依赖）

**2. DiagnosisEngine 名义接口修复**
- `AnalysisModule` IoC 绑定改为 `b.bind(DiagnosisEngine.class).to(AnalyseGraph.class)`
- 补齐 `DiagnosisEngine` 接口签名至 13 个方法（原来只有 6 个），覆盖所有 handler 调用方
- 12 个文件将 `AnalyseGraph` 字段/参数类型改为 `DiagnosisEngine`（handler×9 + ChatAgent + AnalysisModule + DiagnosisReplayService）

**3. BacktestRun 手动 new 改为 Factory 注入**
- 新增 `ScoringSignalProviderFactory` + `KlineMarketDataAccessFactory`（均 @Inject 构造器）
- `AnalysisModule` 绑定两个 Factory
- BacktestRun 注入 Factory，用 `factory.create(strategy)` / `factory.create(benchmark)` 替换 6 处 `new`

### 🟡 中优先级修复

**4. Infoway API Key 硬编码移除**
- `AgentApp.java` 删除硬编码 `INFOWAY_API_KEY` 默认值

**5. HealthCheck lambda 绑定修复**
- `AnalysisModule` 中原 lambda `() -> m` 改为 `AnalysisHealthCheck` 内部类 + 实例绑定

**6. 通配符 import** — 标记为已知但不紧急（项目级习惯，30+ 文件）

### 改动量
- 28 文件（23 修改 + 5 新增），净增 7 行（+116/-109）
- 新增: `Announcement.java`, `FinIndicator.java`, `NewsArticle.java`, `ScoringSignalProviderFactory.java`, `KlineMarketDataAccessFactory.java`

### 验证
- ✅ 全量 11 模块编译通过
- ✅ 93 回测测试 + 56 app 测试全部通过

---

## Session #8 (2026-07-26) — 死代码 + catch 块精简

- 删除 StockScreener/QuoteService/SectorResolver 3 个冗余接口
- 删除 BacktestRun 5 个僵尸字段 + KlineMarketDataAccess 级联死字段
- 删除 computeQualityFlags+dbl (19行) + withRefreshInterval 死方法
- AnalysisBatchHandlers + DataHandlers: 29 处 catch 块提取为私有 error() 方法
- 移除 jujin-agent-data pom 中 2 个未使用依赖
- **22 files, +117/-309, 净减 192 行**

## Session #9 (2026-07-26) — 结构精简：Scheduler 模块合并

- `jujin-agent-scheduler`（仅 1 个 Java 文件）合并到 `jujin-agent-app`
- **10 Maven 模块 → 9 Maven 模块**

### 审计建议（待执行，低复杂度）

| 方案 | 节省 |
|------|------|
| AnalysisDiagnosisSupport 内联到 MarketHandlers | 1 文件 |
| ReportHandlers/CompareHandlers/TrendHandlers 合并到相邻文件 | 3 文件 |
| DebateBullBear + DebateRisk 提取 AbstractDebateRound 基类 | ~200 行重复 |
| AnalystBase 提取 fetchData() DRY 方法 | ~60 行重复 |
