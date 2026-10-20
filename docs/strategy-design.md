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

### 策略调优协议（2026-10-19 起）

回测数字本身是**路径样本**，选错评估口径会把噪声当信号。现行协议：

1. **主判据 = 12 起点平移连续运行**：2022-10 / 2022-11 / 2023-01 / 2023-04 / 2023-07 /
   2024-01 / 2024-04 / 2024-07 / 2025-01 / 2025-04 / 2025-07 / 2026-01 起，统一终点
   2026-10-16（起点间隔 ~2 个月，覆盖不同相位；每个起点都是一次"空仓起步后连续运行"）。
2. **辅证 = 5 个年度窗口**（2022Q4 / 2023 / 2024 / 2025 / 2026-01→09-30）。
3. **采纳门槛 = 12/12 起点不输基线**（minimax 无回退）；总收益合计与夏普作次级排序。
   单起点全程（2022-10 起）只作参考——它只是 12 个起点之一。
4. **变体对比必须在同一评分缓存下**：只改退出/风控参数（不改评分权重），所有变体共享
   同一份逐日评分快照，排除"评分重算差异"这个混淆项。

反面案例（2026-10-19 实测，勿重蹈）：

- 「弱形态亏损退出」（浮亏 >18% 且评分 <50 离场）：单起点全程 +25.39% → **+98.35%**
  （夏普 0.82）、阈值邻域平滑；但 7 起点中 6 个变差 11~63pp、2026 窗口 −8.88% → −26.53%。
  典型单路径过拟合。
- 「硬止损 −20%」：单起点 −8.84%（−34.2pp），63 笔新增 STOP_LOSS 全砍在深亏 —— 价格止损
  在 aigu 中与形态信号时序错配。
- 反之，本轮采纳的 `BEAR_EXIT 60→62`：12 起点合计 +354→+469pp，11 改善 1 持平 0 回退，
  全程 +25.39%→+66.03%（夏普 0.27→0.61 / 回撤 34.3%→28.3%）。

> 数字跨数据口径不可直接对比（复权口径 / K 线修复 / 基准指数修复前后），比较前先确认
> `DATA_VERSION` 与评分指纹一致。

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
| **入场** | **五条件合取**（唯一事实源 `AiguPattern`，回测与选股共用）：综合分 ≥ 门槛（常态 50 / 弱势区 55，弱势区不降反升）+ 多头逆击 ≥50 + 空头杀伤 ≤30 + 路线图 ∈[15,80] + 基本面 ≥60；不满足即淘汰，全市场无合格标的时自然空仓 |
| **选股输出** | `GET /api/selection/aigu`：`selected` = 形态全过（策略真会买），`rejected` = 分数最高但被闸门拦下的（逐条给出未满足条件）；`/api/batch/scores` 每条带 `aiguPattern`/`aiguFail` |
| **出场** | 纯信号驱动：空头逆击（bearStrike ≥ 62，2026-10-19 由 60 上调）/ 放量下跌确认（跌幅≥5% 且量比≥2.0，浮盈≤5%）/ 路线图出货期（阶段<10）/ AIGU 反转（评分<40）/ 无人区（持仓≥250 天且阶段<40）——**不使用 TIME_STOP**（艾古有自己的退出时机判断） |
| **风控** | 硬止损两次实测负优化（`hardStop=false`，`stopLoss` 0.25 仅硬止损开启时生效）；阶梯止盈 +50% 卖 30% / +100% 卖 50%；移动止盈 峰值 30% 后回撤 15% 触发 |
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

### 逐日采集因子（2026-10-16 接入，权重 0 = 待数据积累）

数据层新增三路**逐日采集**缓存（`ConsensusCache` / `MarginCache` / `ValuationCache`，
见 `STORAGE.md`），因子引擎据此新增 5 个客观因子（0-100，中性 50）：

| 因子 | 数据源 | 计算 | 归一化 | 语义 |
|------|--------|------|--------|------|
| `EXPECT_PEG` | 一致预期（东财盈利预测） | 次年预期PE ÷ 明年EPS增速(%) | `peg / 3.0 × 100` | 越高越贵（同 `PEG` 口径） |
| `EXPECT_REVISION` | 一致预期 | 同财年 EPS 预测 vs 20 日前 变化率 | `(rev+5)/10×100`（±5%） | 越高=越被上修 |
| `MARGIN_NET_BUY` | 两融（东财） | 融资净买入 5 日累计（亿） | `(x+5)/10×100`（±5 亿） | 越高=杠杆资金流入 |
| `MARGIN_BAL_RATIO` | 两融 | 融资余额 ÷ 流通市值(%) | `ratio/5×100`（0-5%） | 越高=杠杆越拥挤 |
| `PE_PCTL` | 估值历史（东财日频 PE） | 当前 PE-TTM 在自身历史窗口的分位 | 分位×100（≥120 样本才输出） | 越高=相对自己越贵 |

**前视防护**：三路数据都按 `date ≤ asOf` 截断取最新一条/快照，与 K 线/基本面同规；
一致预期的 EPS 修正按**财年对齐**比较，避免跨年错配。

**权重暂为 0**：三路数据都是本次新采，历史长度不足以覆盖回测窗口
（一致预期始于 2026-10-09、两融始于 2026-08-13、估值分位可回溯至 2024-09，且需 ≥120 样本
⇒ 2025-04 起才有效）。评分函数 `StockFactors.score()` 对缺失因子按中性 50 计入分母 `Σ|w|`，
在历史窗口给非零权重只会**稀释**评分（把分数拉向 50），因此生产权重先置 0，
在 `GarpStrategyDef` / `ValueStrategyDef` / `MomentumStrategyDef` 中登记为待激活。

**定权对照（2026-10-16 实测，PE_PCTL）**：全程 2022-10→2026-10 启用后 value +50.76%→+63.17%、
garp +28.87%→+62.39%，看着像大改善；但把区间收窄到因子**真实有数据**的 2025-04→2026-10，
value 基本打平（+42.66% vs +42.54%）、garp 明显变差（+10.40% vs +0.35%）——全程的"改善"
来自无数据区间的稀释副作用（持仓/仓位被改写），不是因子 alpha。故非零权重**不采纳**；
待覆盖 ≥95% 回测窗口后重跑同窗口对照再定。
（上组数字为**复权口径切换前**的实测；切换后同日重跑基线 value +50.02%/garp +29.17%，
量级一致、结论不变。跨口径数字不可直接对比。）

**回测补算跳过稀疏源**：`ScoringSignalProvider.ensureFactorsPresent` 的"H2 缺因子 →
实时补算"逻辑对 `Factor.DataDep.sparse()`（打板/一致预期/两融/估值/实时）因子直接跳过 —
这类源缺失是常态，补算既填不上又要按日期把全市场重算一遍。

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
