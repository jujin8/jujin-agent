# 策略与回测体系设计

> 版本: v0.0.20 | 日期: 2026-08-21

## 架构总览

### 五模块拆分

```
data (11.6K行) ← strategy (1.9K行) ← backtest (2.4K行)
data ← analyst (7.2K行)
全部 ← backend (5.6K行, 伞模块)
```

| 模块 | 职责 | 关键类型 |
|------|------|----------|
| **data** | 行情接入、存储、模型 | KlineStore, DataFeed, FinDataStore, 19 adapters |
| **strategy** | 评分引擎、荐股、因子定义 | BatchScoreEngine, StrategyDef, StrategyPlugin, FactorPrecomputeService |
| **analyst** | LLM诊股 | AnalyseGraph, 7 analysts, 5 debate, DiagnosisMemory |
| **backtest** | 回测引擎、交易策略 | BacktestEngine, PortfolioManager, 4 TradingStrategies, PerformanceAnalyzer |
| **backend** | HTTP handler、chat、profile、app | AnalysisModule, handlers, AgentApp |

### 依赖方向

```
data ← strategy (评分用数据层)
data ← analyst (诊股用数据层)
data + strategy ← backtest (回测用评分引擎)
data + strategy + analyst + backtest ← backend (IoC组装)
```

---

## 回测引擎

### 核心抽象

```java
BacktestEngine.run(BacktestConfig, SignalProvider, MarketDataAccess, PortfolioManager)
```

四个输入职责分离：
- `BacktestConfig` — 时空边界 + 费率（印花税 0.05% 仅卖出 / 佣金 / 滑点 / 过户费 / 最低佣金）
- `SignalProvider` — 每日决策（评分驱动 或 LLM驱动）
- `MarketDataAccess` — 市场数据（价格、停牌、择时、成交量、历史 K 线）
- `PortfolioManager` — 订单执行、T+1、涨跌停、滑点、每日估值

### 信号 → 组合构建 → 执行（对齐 LEAN Algorithm Framework）

```java
interface TradingStrategy {
    StrategyDef definition();
    Intent assess(DateContext ctx);   // 只表达买卖/加仓意图，不构造 Order
}

// 层级: Intent(信号) → PortfolioConstruction(组合构建, 产出 PortfolioTarget)
//       → OrderExecution(执行, 产出 Order)。RiskManager 为三者门面, 持有会话级 RiskState。
```

- **策略门控必须在意图层完成** — RiskManager 不做无门槛补位（历史缺陷：补位绕过入场门槛）。
- **RiskState 会话隔离** — 每次回测独立实例，并发回测互不污染（历史缺陷：静态 Map 跨回测串扰）。
- **止盈/止损统一由风控层执行**：硬止损（`enableHardStop`，默认关）→ 移动止盈 → 阶梯止盈 → 策略卖出 → 加仓 → 槽位 → 买入。
- **滑点为价格冲击**（`SlippageModel`）：买入抬价/卖出压价；滑点后价位超出当日高低区间 → 不成交并重排（Backtrader slip_match 语义）。
- **未成交重排**：停牌/无开盘价/涨跌停被拒 → 重排最多 3 个交易日，超限丢弃并记录。
- **绩效计算独立**（`PerformanceAnalyzer`）：按笔胜率/盈亏比/平均持有（TradeAnalyzer 口径）、IR/跟踪误差、交易日年化。

---

## 四种交易策略

> 四种策略对应 `StrategyPlugin` 四种 id: `momentum`/`value`/`garp`/`aigu`；
> 每种策略由独立的 `*Plugin`（`quant/strategy/`）注册到 IoC 容器，`@Inject List<StrategyPlugin>` 消费。

### 动量策略 (MomentumStrategy)

核心：趋势在→持有，趋势破→走。无固定持仓期限。

| 维度 | 规则 |
|------|------|
| **入场** | 动量分 ≥ entryGate(44) + Kelly 正期望门（分数段近似表，kellyFilter 0.05）+ 板块热度补正 [-3,+5]；SCALING 首仓 50% |
| **确认期** | confirmDays(3) 后动量分仍达标 → 补满（ADD） |
| **出场** | 择时 0 档清仓 / 信号反转(动量分<30) / 排名坠落(>500 或 >holdCount×2) / 趋势衰减(入场回落>30) / 去弱留强 |
| **风控** | 硬止损(可配置) / 移动止盈 / 阶梯止盈（RiskManager 统一执行） |
| **择时** | TREND_AWARE: 65→5, 50→3, 40→1, else→0（熊市全撤） |
| **topN** | 15 → 持仓 ≤ 8 |

### 价值策略 (ValueStrategy)

核心：等价值回归，越跌越买。

| 维度 | 规则 |
|------|------|
| **入场** | valueScore ≥ 55 AND fundamentalScore ≥ 40 AND valuationScore ≥ 55 + AIGU 择时门控（counterStrike/consolZone/bearStrike） |
| **出场** | 止盈 +50% / 持仓到期 maxHolding(500天) / 估值过高(<25) / 基本面恶化(<40) |
| **加仓** | 三档浮亏加仓：-10%/-20%/-30% → 底仓 2×/3×/5×（valueScore ≥ 65） |
| **择时** | CONTRARIAN: 回撤越深 → 部署越多（常态3/轻度4/深熊5） |
| **入场模式** | SCALING（RS 加速度 < 45 → QUARTER 底仓监测） |
| **topN** | 10 → 持仓 ≤ 5 |

### GARP 策略 (GarpStrategy)

核心：成长+估值双优，永不空仓。

| 维度 | 规则 |
|------|------|
| **入场** | garpScore ≥ 35，按排名买入 |
| **出场** | 止盈 +30% / 持仓 > 150 天 / 评分 < 25 / 路线图出货期(<10) |
| **换股** | 每 45 天审视，评分差 > 20 才换 |
| **择时** | NEUTRAL: 65→5, 35→3, 20→1, 保底 3 只 |
| **因子** | PEG / 营收增速 / 盈利增速 |
| **topN** | 10 → 持仓 ≤ 10 |

### Aigu 策略 (AiguStrategy)

核心：艾古理论（反者道之动），趋势反转 + 量价结构。

| 维度 | 规则 |
|------|------|
| **因子** | REVERSAL / ACCUMULATION / ROADMAP / COUNTER_STRIKE / BEAR_STRIKE / CONSOL_ZONE 等艾古因子（见 `AiguStrategyDef` 权重表） |
| **入场** | aiguScore 排名 + 艾古买点（趋势反转/量价结构） |
| **出场** | 纯信号驱动：路线图出货期 / AIGU 反转 / 每 200 天换股审视——**不使用 TIME_STOP**（艾古有自己的退出时机判断，平均持股 ~200 天） |
| **风控** | 硬止损实验（15%/30%）负优化已回退（`hardStop=false`，stopLoss 0.30 保持） |
| **择时** | 内部 CONTRARIAN 择时；`TimingGate` 门控对 aigu 豁免（弱市买点恰是启动点） |
| **定位** | 与 value/momentum/garp 并列的第 4 种策略，CLI `--strategy aigu` 可选 |

### 择时门控 (TimingGate)

`TimingGate` 在策略内部择时之上叠加一层入场门控：新仓按 timingScore 分级拦截——`<45` 全拦、`45-60` 缩仓 25%（QUARTER）、`60-75` 缩仓 50%（SCALING）、`≥75` 放行；**卖出永不拦截**。**value/aigu 豁免**（value 逆向逻辑、aigu 弱市买点恰是启动点，另 aigu 用 AIGU 择时自身拦截）。CLI `fa backtest --timing5/3/1` 与 `POST /api/backtest/run?timing5/3/1` 传参。

### wavePosition 因子（2026-08 修复）

红5末升段（raw 75-90）不再满分，线性降 100→40；牛市放宽系数 `bullRelax`（基准 000905 120 日动量 >15% 时降分系数=0，否则=1）——修复"52 周新高 + 强动量被满分误选"（药明康德案例）。`chaseFilter` 追高拦截（近 5 日涨幅 > 25%）机制已实现+测试，实测负优化默认关闭（=0）。

---

## 因子体系

### 四维基础分 (0-100)

| 因子 | 来源 | 说明 |
|------|------|------|
| **技术** (tech) | KlineStore → TechnicalSummary | MA排列、MACD、RSI、布林、量价 |
| **基本面** (fund) | FinDataStore (H2 fin_data) | ROE、净利、营收 |
| **情绪** (sent) | NewsCache | 新闻量+正负面比例 |
| **流动性** (flow) | K线成交量 | 换手率代理（因子内嵌计算） |

### 风格权重 (StrategyDef)

| 策略 | 技术 | 基本面 | 情绪 | 流动性 | 基准 |
|------|:---:|:---:|:---:|:---:|------|
| **动量** | 0.28 | 0.20 | 0.32 | 0.20 | 399006 |
| **价值** | 0.10 | 0.60 | 0.10 | 0.20 | 000905 |
| **GARP** | 0.30 | 0.40 | 0.15 | 0.15 | 000906 |

### 增强因子

| 因子 | 类型 | 说明 |
|------|------|------|
| **择时** | 仓位控制 | 基于基准趋势/波动率/回撤/成交量 → 0/1/3/5 档仓位 |
| **PEG** | GARP专属 | price ÷ EPS ÷ 盈利增速 → 估值合理性 |
| **盈利增速** | GARP专属 | YoY net profit growth rate |
| **营收增速** | GARP专属 | YoY revenue growth rate |
| **凯利** | 动量专属 | 分数段 Kelly fraction → 仓位权重 + 入场过滤 |

### 择时评分 (TimingScoreUtil)

0-100 分, 50 为中性:

```
趋势方向 (±40): MA20/MA10/MA60 排列
波动率   (±25): 20日年化波动率 → 低波加分、高波扣分
回撤深度 (±25): 距 60 日高点回撤 → 浅回撤加分、深回撤减分
成交量   (±10): 今日量 vs 20日均量 → 放量加分、缩量扣分
```

---

## Walk-Forward 验证

> **已移除**：`WalkForwardRunner` 样本外验证机制在策略体系重构（v0.0.17）中删除。
> 当前回测引擎直接全区间运行，不再做滚动训练/测试窗分割。
> 如需恢复样本外验证，可基于 `BacktestEngine` 自行实现滚动窗口。

---

## 关键数据修正

### A 股现行费率（2026-07 审计更新）

| 费用项 | 费率 | 方向 | 建模位置 |
|---|---|---|---|
| 印花税 | 0.05%（万分之 5） | 仅卖出 | BacktestConfig.DEFAULT_STAMP_TAX（2023-08-28 下调） |
| 佣金 | 0.025% 默认，**最低 5 元/笔** | 双向 | commission + minCommission |
| 过户费 | 0.001%（十万分之一） | 双向 | transferFee（2022-04-29 沪深统一） |
| 滑点 | 0.1% 默认 | 价格冲击（非费用） | SlippageModel — 买入抬价/卖出压价，超出当日高低区间不成交 |

### 基本面出版延迟

`FactorEngine` 读取 H2 fin_data（`FinDataStore`）时按 `publishLagDays` 过滤 — 季报须 `reportDate + 90天 ≤ asOf` 才视为已公布。修正了未来信息泄露。

### 涨跌停 / 整手 / T+1

- 涨跌停价 = 前收盘 × (1±幅度)，按**成交价（次日开盘）**判定（非收盘价）；
  主板 ±10% / 创业板·科创板 ±20% / 北交所 ±30% / ST ±5%
- 整手：主板 100 股；科创板（688/689）最小 200 股、1 股递增
- T+1：`SettlementModel.tPlusOne()` 可插拔（可转债 T+0 自定义 `SettlementModel`）

### 未成交重排

停牌/无开盘价/涨跌停被拒/滑点超出区间 → 订单重排最多 3 个交易日，超限丢弃并记录日志。

---

## CLI

| 命令 | 说明 |
|------|------|
| `fa b --strategy momentum --from 2025-10 --to 2026-07 --topN 5` | 策略回测（momentum/value/garp/aigu） |
| `fa b --latest` | 查看最近结果 |
| `fa score 600519 --strategy aigu` | 单股指定策略评分 |
