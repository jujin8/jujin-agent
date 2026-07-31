# 回测框架全面审计报告

> 日期: 2026-07-31 | 范围: `jujin-agent-backtest` 模块（35 主类 + 9 测试类）+ 调用方
> 对照框架: QuantConnect LEAN / Zipline / Backtrader（官方文档 + GitHub 源码 + DeepWiki 交叉验证）

## 结论摘要

jujin-agent 自研 A 股日线回测引擎架构方向正确（四层分离、次日开盘成交防前视、A 股规则模拟），
三家主流框架均无 A 股原生支持（LEAN 官方论坛确认中国实盘不支持、回测需自定义数据源），自研是正确路径。
本审计发现 **2 个 P0 缺陷、6 个 P1 缺陷** 并已全部修复，另吸收主流框架 6 项架构改进。

---

## 一、现状诊断

### 架构亮点（与主流框架同构）

| 现状 | 对标框架 |
|---|---|
| 四层分离：评分层(strategy) → 信号层(SignalProvider/TradingStrategy) → 组合层(PortfolioManager) → 引擎(BacktestEngine) | LEAN AlgorithmManager 分解、Backtrader cerebro→strategy→broker |
| 可插拔 FeeModel / FillModel / SlippageModel / SettlementModel 函数式接口 | LEAN ICommissionModel/ISlippageModel/IFillModel/ISettlementModel |
| 引擎不关心信号来源（评分驱动 / LLM 驱动双实现路径） | LEAN 算法宿主 |
| 收盘决策 → 次日开盘成交，消除前视偏差 | Zipline bar memoization、Backtrader "x+1" 语义 |
| T+1、涨跌停（板块差异化 10/20/30%、ST 5%）、整手（100/200）、最低佣金 5 元、过户费 | 多数开源框架不具备的 A 股规则模拟 |
| 会话级 PortfolioManager / RiskState（每回测独立实例） | LEAN 每算法实例独立账户 |
| 两阶段订单处理（Phase1 退出释放现金 → Phase2 入场） | 经典 order-of-orders 处理 |
| 评分预计算（H2 + JSONL 磁盘缓存） | Zipline Pipeline 的横截面因子批算思想 |

### 已修复的问题（本次审计）

#### P0 — 严重

1. **多策略回测静默失效**（`MultiStrategySignalProvider`）
   直接调用已废弃的 `evaluate()`，而 Momentum/Value/Aigu 已迁移 `assess()`（evaluate 覆写被移除），
   多策略回测中仅 GARP 在交易。**修复**：全部策略迁移 `assess()`，多策略经共享 RiskManager 执行，
   补真实策略集成测试。

2. **RiskManager 静态状态跨回测污染**（`RiskManager`）
   `PEAK_GAIN/PARTIAL_LEVEL` 静态 Map 仅以 code 为 key，并发回测互相覆盖止盈追踪状态。
   **修复**：`RiskState` 会话级实例，由 SignalProvider 工厂每回测创建一份。

#### P1 — 高

3. **重构丢失动量入场门控**（`MomentumStrategy`）
   entryGate(44)/Kelly 过滤/板块补正全部变死配置（Kelly/板块补正经查 git 全史从未接入执行层）。
   **修复**：恢复 entryGate 门槛，按设计文档规格实现 Kelly 分数段近似表 + 板块热度补正，
   买入意图带 EntryMode.SCALING 分批建仓。

4. **止损/时间止损死代码**（`StrategyParams` + `RiskManager`）
   stopLoss/enableHardStop 配置了但从不执行。**修复**：接通可配置硬止损（默认关闭，行为不变），
   旧版 -10% 止损语义由参数显式控制。

5. **涨跌停判定与成交价错位风险**
   成交价 = 次日开盘价，但缺开盘价时 `priceFor` 回退收盘价 → 停牌股以错误价格成交。
   **修复**：显式成交价缺失 = 无法成交（返回 0，重排队），不回退收盘价；补 3 个判定测试锁定语义。

6. **未成交订单静默丢弃**
   设计文档说"延迟到次日"，实现直接 clear。**修复**：重排最多 3 个交易日，超限丢弃并记录日志。

7. **A 股费率默认值过时**
   印花税默认 0.1% 是 2023-08-28 前的费率（现行 0.05%）；缺过户费。
   **修复**：`DEFAULT_STAMP_TAX = 0.0005`，新增 `transferFee = 0.00001`（双向）。

8. **动量择时档位被覆盖**
   `if (targetCount < 8) targetCount = 10` 使 TREND_AWARE 熊市空仓完全失效。
   **修复**：移除覆盖，恢复"弱趋势清仓等待"语义。

#### P2 — 中（部分修复）

9. **胜率指标定义误导**：winRate 原为"日收益>0 天数占比"。**修复**：改为按笔胜率（TradeAnalyzer 口径），
   新增 profitFactor / avgHoldingDays / informationRatio / trackingError。
10. **年化口径混用**：日历日/365 vs 交易日/252。**修复**：统一按实际交易日（records.size()/252）。
11. **kellyFilter/sectorBoost/entryGate 死配置**：见 P1-3。
12. **KLineCacheManager 死代码**：零引用。**已删除**。
13. **scoreRefreshInterval 未接线**：**已修复**（工厂按策略参数注入）。
14. **Enter 订单序列化用决策价**：**已修复**（优先实际成交价，与 Exit 一致）。
15. **科创板/ST 建模缺失**：**已修复**（688/689 最小 200 股 1 股递增、ST ±5% 涨跌幅）。
16. **文档漂移**：见本文档 + `docs/strategy-design.md` 更新。
17. **MultiStrategyConfig.balanced() 注释错误**：**已修复**（实际 3:3:2:2 四策略）。
18. **除权除息依赖复权价**：数据层无复权元数据（见"已知边界"）。

---

## 二、主流框架设计对比

| 维度 | LEAN | Zipline | Backtrader | jujin-agent（审计后） |
|---|---|---|---|---|
| 时间推进 | 事件流 + Time Frontier | 交易日历驱动 | bar-by-bar + peek 同步 | 逐交易日历日推进 ✅ |
| 防前视 | EndTime 纪律 | PIT + Pipeline 时序 | 收盘下单→次bar开盘 | 收盘决策→次日开盘 ✅ |
| 信号→订单 | Insight → PortfolioTarget → Execution | Blotter + target 单 | Strategy.next + sizer | Intent → **PortfolioTarget** → Order ✅ 新增 |
| 现实模型 | 5 接口正交 + BrokerageModel 装配 | slippage/commission 可插拔 | slip_match + CommInfoBase | Fee/Fill/Slippage/Settlement 四接口 ✅ 新增 |
| 策略数据能力 | History API + 指标库 | Pipeline + history | Lines + 100+ 指标 | **historyBars + TechIndicator** ✅ 新增 |
| 指标 | PortfolioStatistics | pyfolio/empyrical | Analyzers | **PerformanceAnalyzer**（按笔胜率/IR/盈亏比）✅ 新增 |
| WFA | 无原生 | 无原生 | optstrategy | **WalkForwardRunner**（IS/OOS 双栏）✅ 新增 |
| 公司行为 | 拆股/分红事件 | 调整表 PIT | 不处理 | 依赖复权价（文档声明） |

### 值得吸收的关键设计（已落地）

1. **LEAN Algorithm Framework 的 Target 中间层**：信号不含价格 → 结构上防前视。
   已落地：`PortfolioTarget` + `PortfolioConstruction` + `OrderExecution`，`RiskManager` 为门面。
2. **现实模型正交化**：滑点从费用模型移出，改为价格冲击（`SlippageModel.constant`），
   买入抬价/卖出压价，滑点后价位超出当日高低区间 → 不成交（Backtrader slip_match 语义，重排队）。
3. **T+1 结算模型化**：`SettlementModel` 接口（T+1 默认，T+0 可插拔）。
4. **成交量闸门**：`MarketDataAccess.volume()` — 当日无成交量 → 不可成交。
5. **pyfolio/empyrical 指标口径**：按笔胜率、盈亏比、平均持有、IR/跟踪误差、交易日年化。
6. **Zipline history 语义**：`historyBars()` + `TechIndicator`（SMA/EMA/动量），策略可自算指标。
7. **A 股现行费率**：印花税 0.05% 仅卖出、佣金最低 5 元、过户费 0.001%。

### 已知边界（未建模，文档声明）

- **复权**：数据层无复权元数据，K 线应为前复权价；现金分红不进现金科目；
  涨跌停价基于复权价计算存在理论偏差（分红外溢影响小）。
- **成交量感知部分成交**：当前为二元闸门（有量成交/无量拒绝），未实现按成交量占比部分成交
  （LEAN VolumeFillModel）。需要预计算侧补充日成交量列。
- **WFA 未接入 HTTP/CLI**：`WalkForwardRunner` 为库级入口，接入 `fa` 命令为后续工作。

---

## 二·五、EventBus 事件化强化（2026-08-01）

回测/评分域接入 Freeway EventBus，进度从"拉模式轮询"变为"推模式事件"：

| 通道 | 机制 |
|---|---|
| 回测生命周期 | `BacktestEvents`（Started/Progress/Completed/Failed/OrderExecuted）→ `BacktestEventSink`（引擎容器无关）→ `BacktestEventBridge`（app 侧发布 EventBus） |
| SSE 广播 | `SseBroadcaster` — 每客户端串行队列 + 虚拟线程消费者。`SseEmitter.send` 是同步阻塞写，慢客户端不再拖住发布线程 |
| 进度节流 | `BacktestEventBridge.progress` 1 次/秒（终态即时）— 250 事件/回测降为秒级 |
| WebHook | 异步虚拟线程发送（不阻塞回测 VT） |
| CLI | `fa b` 从每秒轮询迁 SSE 订阅（按 runId 过滤，完成/失败事件驱动），断流/60s 无事件自动回退轮询 |
| 预计算/批量进度 | `ProgressEventsPublisher` — 2s 采样 `PrecomputeGlobals` + 批量状态 → `PrecomputeProgress`/`BatchStatusChanged` 事件（strategy 模块零侵入） |

**设计要点**：发布侧同步保序（`publishAsync` 无顺序保证，进度事件乱序=进度回退），
广播侧异步发送，节流合并降量。CLI 轮询接口保留作兼容。

## 三、测试状态

`mvn -pl jujin-agent-backtest test` → **114 例全部通过**（审计前 97 例含 1 例编译失败）。

新增/更新测试：
- `MultiStrategyTest`：真实策略 assess 集成测试（多策略产生订单 + 去重）
- `MomentumStrategyTest`：门控/择时清仓/硬止损(可配置)/移动止盈/阶梯止盈/确认期满仓/rankFloor/趋势衰减（14 例）
- `ValueStrategyTest`：AIGU 门控/止盈/三档加仓（9 例）
- `GarpStrategyTest`：止盈/时间止损/替换（8 例）
- `BacktestEngineTest`：未成交重排/超限丢弃（+2）
- `PortfolioManagerTest`：开盘价涨跌停判定/无开盘价不成交/滑点执行价（+4）
- `WalkForwardRunnerTest`：滚动窗口/训练窗选参/IS/OOS（+2）
- `MarketDataAccessTest`：成交量/历史数据/指标工具（+3）
- `PerformanceAnalyzerTest`：按笔统计（ADD 成本重算/REDUCE+Exit 两笔/空记录，+3）
