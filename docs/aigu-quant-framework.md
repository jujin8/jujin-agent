# 艾古量化框架（Phase 1）

> 状态：**Phase 1 已落地（2026-11-25）**。只新增纯诊断框架；
> 现行 `AiguStrategy` / `AiguPattern` 的买入、卖出、门控行为**完全未改**。

## 1. 为什么不是“一个 Aigu 分数”

艾古理论包含两类不同市况的逻辑：

- **底部反转**：R2 有效逆击、R3 超买回吐完成、R4 双底、R5 空头三浪衰竭、R8 缩量下跌；
- **强势延续**：R7 超买区再放量；现行 `AiguPattern` 的五条件本质上是这一路。

把它们压成一个 0–100 分，等于把“低位反转”和“高位突破”混在一起；历史实测也表明，
把现行 `aigu` 改成“长期横盘→阴出→阳现”的基座反转在 12 起点网格上 8/12 回退。
因此 Phase 1 只做**可解释的信号层**，不改交易。

## 2. 分层

```text
Layer 0  AiguPrimitives   获利盘/供给/区间/量能/超买超卖/逆击/浪形/IPO
Layer 1  AiguSignals      R1..R8 + intradayVeto + supplyVeto
Layer 2  AiguAssessment   regime + direction + confidence + reasons + invalidation
Layer 3  AiguStrategy     交易层（Phase 2+ 才接入；本阶段不动）
```

实现位置：

| 类 | 作用 |
|---|---|
| `factor/AiguPrimitives` | 基元快照 |
| `factor/AiguSignals` | R1–R8 与两个否决项 |
| `factor/AiguAssessment` | 诊断结果（含 `describe()` 一行摘要） |
| `factor/AiguAnalyzer` | 纯函数计算，不读库/不发网络 |
| `factor/AiguDiagnosisService` | 单股按需诊断，读 `KlineReadPort` 的前复权日线 |

## 3. 信号（初值，未做样本外校准）

| 信号 | 方向 | 当前量化口径 |
|---|---|---|
| R1 震荡放量盘整 | 空/否决 | 20–120 日窄幅区间 + 当日振幅 ≥ max(3%, 1.4×ATR) + 量比 ≥1.5 + 收盘未破上沿 |
| R2 多头有效逆击 | 多 | 下跌趋势（收盘 < 60 日均线且 20 日收益 <0）+ 放量反包/长下影 + 收盘站上前阴开盘 |
| R3 超买回吐完成 | 多 | RSI≥70 + 最近 10 日（不含当日）宽度 ≤5% + 之前缩量 + 低开高走放量收复 |
| R4 双底 | 多 | 两个相似低点（差 ≤4%）+ 放量突破两低点之间的颈线 |
| R5 空头三浪 | 多 | 最近一个清晰的六拐点下跌结构 + R2 逆击 |
| R6 次新股形态 | 多（低置信） | 上市 2–60 个交易日；首日长阴 + 逆击/吞没/晨星/多方尖兵；无历史分钟线，用日线代理 |
| R7 强势延续 | 多（强趋势） | RSI≥70 或 20 日乖离 ≥8% + 创新高 + 上涨日均量/下跌日均量 ≥1.2 + 获利盘 P≥0.55 |
| R8 缩量下跌 | 观察 | 新低 + 成交量新低或 5/20 日均量 ≤0.7；只作前兆，不单独买 |
| 日线代理否决 | 否决 | 量比 ≥1.5 且（长上影 ≥0.6 且收盘位置 ≤0.3，或假突破）；超买区缩量良性回吐豁免 |
| 上方供给否决 | 否决 | 上方衰减量占比 ≥35% 且最近供给桶距现价 ≤5% |

`AiguPrimitives` 中的获利盘/供给地图是**成交量时间衰减近似**：

```text
w_i = V_i × 0.5^(age_i / 60)
P = Σ w_i [typicalPrice_i < close] / Σ w_i
```

不是真实筹码分布，也没有自由流通股本；输出中必须保留这个口径说明。

## 4. 诊断输出

```java
var a = new AiguDiagnosisService(klineReadPort).diagnose("600519", LocalDate.now());
System.out.println(a.describe());
```

输出包含：

- `regime`：`DISTRIBUTION / BOTTOM_REVERSAL / TREND_CONTINUATION / NO_TRADE`
- `direction`：`BULL / BEAR / NEUTRAL`
- `confidence`：启发式 0–100，不是概率
- `reasons` / `invalidation`
- R1–R8 每个信号的 `active / strength / reason`

## 5. 本阶段明确不做

- 不修改 `AiguStrategy` 的买卖行为；
- 不修改 `AiguPattern` 的五条件门控；
- 不新增 `Factor`、不改 `precomputed_factors_v2`、不 bump `DATA_VERSION`；
- 不把 R1–R8 接入回测/选股（Phase 2 起才做否决项 A/B）；
- 不做真实做空：当前系统是长仓组合，R1/空头信号只用于回避/卖出；
- 不把“庄”作为必要条件：按公理“机构=散户”，只使用可观察的量价/供给。

## 6. 后续阶段

1. **Phase 2**：把 R1、日线代理否决、上方供给否决作为现有五条件的“减法”过滤，12 起点网格验证；
2. **Phase 3**：R2/R3/R4/R5/R6 作为独立买入通道，逐通道 A/B；
3. **Phase 4**：退出、做空镜像、诊断 API/工具与前端展示。

任何阶段通过 minimax 无回退后，才允许改变生产交易行为。
