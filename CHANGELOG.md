# Changelog — 架构演进轮次

> 最后更新: 2026-10-19 | jujin-agent v0.1.11

---

## K 线数据正确性修复 + 全量重算重跑（2026-10-19）

起因：复权口径收敛后做数据体检，发现**非交易日 K 线行**长期留在日线上（写盘管线旧缺陷，
现行写入路径已不再产生），并牵出周/月线口径错位、交易日历缺表、聚合周期量能闸门静默
丢弃三类缺陷。**全部修复 + 重跑**。备份：`~/.jujin-agent/backup/kline-20261019/`
（daily 1,119 + wm 10,552 文件 + 被删行原始 56 字节记录 `removed_rows.jsonl`）。

### 缺陷与修复

| # | 缺陷 | 量化 | 修复 |
|---|------|------|------|
| 1 | 日线含非交易日行（旧管线把"周线值 ± 1 天"混进日线；读路径再乘复权因子 → 复权后假跳变，如 688360 真实 26.73 → 04-29 脏行后 3.27 → 9.52） | **24,086 行 / 1,119 只**（2011–2026；回测窗口内 22,165 行 / 1,059 只） | 按"指数日历并集"逐行清理（原子写 + 与备份逐行字节校验零差异），被删行全量留档 |
| 2 | 周/月线口径错位（同日期收盘与日线比值异常） | 周线 197 只 / 月线 884 只 | 全市场重建：删旧 `_W`/`_M` 后用 `aggregate(原始价日线)` 重写 |
| 3 | `weekKey` 混用 `WEEK_BASED_YEAR` + **`ALIGNED_WEEK_OF_YEAR`**（对齐周 ≠ ISO 周，跨年错位） | 2023/2025/2026 年周线错位；5,219 只周线仅覆盖近 3 年 | 改为真 ISO 周键（与 `TechnicalSummary.computeWeekly` 的 `YYYY-'W'ww` 一致） |
| 3b | 同类错位另有两处：`TechnicalSummary.computeWeekly` 用 `DateTimeFormatter("YYYY-'W'ww")`（`Y/w` 依 Locale 的 WeekFields，en_US 周日起首）；`SinaKLineAdapter.aggregate` 亦用对齐周 | 年边界聚合可能错位（fallback 写盘 / feed 展示） | 三处统一为显式 ISO 键（`WEEK_BASED_YEAR` × 100 + `WEEK_OF_WEEK_BASED_YEAR`） |
| 4 | `derivePeriodFromDaily`（Backfill + DataServiceImpl 兜底）用 `query()`（前复权）当原始价写盘 → 双重缩放 | 197 周线 / 884 月线口径异常的主因 | 改 `queryRaw()` |
| 5 | `KlineStore.sanitize` 只丢周末行，节假日行可写入 | 2024-02-09、2024-04-04 各约 900 只 | 增 CN 显式假日硬闸（2021–2029 编表区间内，区间外不误杀） |
| 6 | 聚合周期量能闸门沿用单日上限 → 高成交股票周/月 bar 被静默整批丢弃 | 688981 月线 76/76 全丢、周线 195/317 | 上限按周期放大（周 ×6、月 ×26），日线闸不变 |
| 7 | `TradingCalendar` 缺 2021 整年 18 个休市日、缺 2026-02-23（春节连休尾）、误标 2026-04-07（真交易日） | 预计算把休市日当交易日 → 因子表 19 个垃圾日期；回测漏 2026-04-07 | 补 18 + 1、删 1（指数 K 线实证） |
| 8 | H2 垃圾日期行（历史运行残留） | 因子 **223,499** 行 / 技术 **26,358** 行 / `daily_chunk` 193 天 / `market_context` 523 天（含 2020 年） | 按日历删除；重跑后因子/技术各 **1,400 天**、chunk/context 与日历完全一致 |

清理后全市场校验：日线非日历行 **0**；周/月线日期集合与"日线 ISO 周/月聚合"**全部 5,450 只一致**；
抽样 300 只 OHLC 聚合值与日线推导一致；同日期收盘口径异常 **0**；周线覆盖由 2023-10 起扩展至完整日线区间。

### 重跑（修复后数据 + 重算因子/技术指标，非交易日期生效）

| 口径 | 旧（污染数据） | **新（修复后）** | 基准 |
|------|---------------|-----------------|------|
| 2022Q4 | +10.21%（2 笔） | **+10.21%**（2 笔） | +2.63% |
| 2023 | +8.31%（5 笔） | **+8.31%**（5 笔） | −7.42% |
| 2024 | +29.29%（12 笔） | **+22.37%**（14 笔） | +5.46% |
| 2025 | +20.60%（8 笔） | **+21.30%**（6 笔） | +30.39% |
| 2026（至 09-30） | +9.05%（12 笔） | **−8.88%**（8 笔） | −0.41% |
| **连续 2022-10-01 → 2026-10-16** | +11.39% / 夏普 0.11 / 胜率 55.9% | **+25.39% / 夏普 0.27 / 回撤 34.3% / 34 笔 / 胜率 61.8%** | **+18.53%** |
| momentum 同区间 | +63.42%（157 笔） | **+81.15%**（150 笔） | +21.12%（399006） |

- **连续口径首次跑赢基准**（+25.39% vs +18.53%）：此前"连续跑输买入持有"是污染数据下的假象。
- **窗口盈利 5/5 → 4/5**：2026 窗口由 +9.05% 翻为 −8.88%——旧结果的主要盈利仓（002916
  +55.6/+49.7、002463 +39.4）在新数据下不再入选，而旧结果中途入选的 688195（污染 164 行）
  等已剔除；2024 窗口 29.29%→22.37% 同理（12→14 笔，交易结构变化）。
- 基准收益差异（+17.96%→+18.53%）已解释：旧运行误把 2026-02-23（休市）当迭代日、漏掉
  2026-04-07（真交易日），基准净值序列整体错位一天。
- 变化不全是 K 线修复：稀疏源缓存（新闻/资金流/两融/一致预期）在两次运行间也有更新；回测对
  `GROWTH_ACCEL`/`PEG` 做实时补算（二者权重 0，不在 aigu 评分内，对本表无影响）。跨数据口径
  的数字不可直接对比（沿用既有约定）。

### 回归防护

- `KlineStoreTest` +2（节假日硬闸 / 聚合周期量能闸）、`TradingCalendarTest` +2（2021+2026 修正 /
  显式假日 API）、新增 `TencentFqKLineAggregateTest` 2 项（ISO 周跨年聚合 / 月聚合）、
  `TechnicalSummaryWeeklyTest` 1 项（ISO 周跨年聚合）。
- 全量测试 **344 项 0 失败**（Data 134 / Quant 116 / Analyst 29 / App 65，跳过 2）。

---

## 远端"逐日采集因子接入"合并 + 基线再复验（2026-10-16）

> ⚠️ 本节的 5 窗口数字取自**含污染 K 线**的数据，已被 2026-10-19 修复轮取代（见上）。

合并远端 2 个提交（`f308ca0` 一致预期/两融/估值历史接入因子引擎、`12792d6`
补 2026-10-07 休市日 + 同日去重 + 新因子定权）。两边真重合**仅 CHANGELOG.md**
（不同区段，自动合并成功），代码零冲突。

### 审查要点（是否影响我方口径/基线）

- 新增 5 因子（`EXPECT_PEG`/`EXPECT_REVISION`/`MARGIN_NET_BUY`/`MARGIN_BAL_RATIO`/
  `PE_PCTL`）**权重 0**（待数据积累）；`FactorEngine` 改动为纯增量（新增可选参数
  与新数据源），既有因子算法未动 → 存量因子值不变。
- `DataDep.sparse()` + `Factor.sparseSource()`：稀疏源（逐日采集/打板/实时）跳过
  回测实时补算——与本地可复现性修复同向；`ScoringSignalProvider` 的"逐日期独立
  判定"逻辑保持不变（未被回退）。
- `TradingCalendar` 补 2026-10-07 休市日——在本次复验窗口之外。

### 合并后重算与复验（后端已换合并后代码）

因子预计算 2021-01-01 → 2026-10-16（约 20 分钟）+ 技术指标（约 4 分钟）后，
5 窗口结果与合并前**逐项相同**，说明合并未扰动基线：

| 窗口 | 收益 | 夏普 | 最大回撤 | 交易 |
|------|------|------|---------|------|
| 2022Q4 | +10.21% | 1.36 | 8.74% | 2 |
| 2023 | +8.31% | 0.45 | 14.95% | 5 |
| 2024 | +29.29% | 1.01 | 23.69% | 12 |
| 2025 | +20.60% | 0.82 | 14.39% | 8 |
| 2026 | +9.05% | 0.44 | 32.06% | 12 |

注：合并后单窗口回测耗时上升（>240s，此前约 60-120s）——新数据源（一致预期/
两融/估值缓存）的加载开销，属可接受成本，如需可后续加缓存/跳过。

---

## 复权口径修复合并 + 收敛校验；以及"窗口指标 ≠ 连续运行"的重要发现（2026-10-16）

### 合并对端的独立修复（`9572da1`）

对端 `c8fe54c` 与本地 `3542331` 是同一问题的独立修复，取舍后**采用对端实现为基础**
（更彻底）：`SinaAdjFactorClient.parse()` 遇非 qfq 载荷抛 IOException（区分"合法空
响应"）、重推"东财有分红但幅度源无数据"记 skipped 且不写盘、闸门拦下保持原状不写盘、
`backfillAdjFactor` 把 -1/3/4 冒泡为阶段错误、`Stats` 增 skipped/fallback。

本地补回：
- 回归测试 7 项——`AdjFactorBuilderTest` +3（健康合并判可信 / 闸门拦下判不可信且给
  东财退路 / 幅度源为空与纯东财等价、由调用方处置）；新增 `SinaAdjFactorClientTest` +4
  （非 qfq 载荷必抛异常 / 合法空响应返空 / HTTP 非 200 抛异常 / 倒序翻转 + f≤0 过滤）。
- 退化率聚合告警：skipped+fallback 占比 >20% 时 ERROR（逐股告警会被淹没，且
  `changed>0` 时 `noChange()` 分支不触发，中间态需要比例兜底）。

职责分工明确化：**builder 只负责"算得对不对"，"该不该写盘"由调用方判定**；
三处写入方（实时适配器 / `DataBackfillService.refreshFactors` / `backfillAdjFactor`）
全部走 `AdjFactorBuilder` 同一合并推导。

### 全市场收敛校验（并行 16 线程，110 秒/遍）

| 遍次 | scanned | changed | unchanged | noData | skipped | fallback | failed |
|------|---------|---------|-----------|--------|---------|----------|--------|
| 第 1 遍 | 5532 | **7** | 5438 | 76 | 1 | 10 | 0 |
| 第 2 遍 | 5532 | **0** | **5445** | 76 | 1 | 10 | 0 |

第 1 遍的 7 只差异来自**数据源抖动**（首次重推时这些股幅度源恰好为空、按当时的策略
写入了东财单源内容；本次取到完整幅度源 → 合并口径覆盖）。第 2 遍 `changed=0` ——
**磁盘与代码口径完全一致**。校验后按新口径重跑因子 + 技术指标（7 只股票的行已刷新），
窗口结果不变。

退化清单 11 只（可见、非静默）：闸门拦下 10 只（`000789` `000887` `000911` `600052`
`600092` `600381` `600664` `600752` `600883` `600884`）、幅度源无数据 1 只（`689009`
CDR）。抽验根因：这些股票的新浪序列存在**向上断点**（如 600381 在 2014 年 f 从
0.124 跳到 1.0、000887 在 2007-03-30 倍率 0.327），且多为退市/重组老股；
其中 4 只（000911/600092/600381/600752）**本无因子文件**，按"保持原状"策略不写盘。

### ⚠️ 重要发现：五窗口 5/5 ≠ 连续运行结果（aigu）

> ⚠️ 2026-10-19 更新：本节的 5 窗口/连续运行数字产生于**含污染 K 线**的数据。修复后重跑：
> **4/5 窗口盈利**（2026 为 −8.88%）、**连续 +25.39% 跑赢基准 +18.53%**（夏普 0.27）。
> "窗口制指标系统性偏乐观"这一**机制结论仍然成立**（差异来自空仓起步可选当期最强形态股），
> 但"连续跑输买入持有"已被修复轮推翻。具体数字以顶部 2026-10-19 节为准。

同一份代码、同一份数据，aigu 的两个口径差一个数量级：

| 口径 | 结果 | 说明 |
|------|------|------|
| 5 窗口独立跑（各以 100 万空仓起步） | **5/5 全盈利** | +10.21 / +8.31 / +29.29 / +20.60 / +9.05（链式 ≈ +103%） |
| 连续运行 2022-10-01 → 2026-10-16 | **+11.39% / 夏普 0.11 / 回撤 34.3%** | 基准 **+17.96%** —— 跑输买入持有 |

**证据链**（两者差异不是引擎问题）：
- 连续运行 2022-12-30 净值 1.1021，与 2022Q4 单窗口 **+10.21% 完全一致**——同起点同结果；
- 分歧出现在持仓延续之后：连续运行 2023 段 **-12.9%**（单跑 2023 窗口 **+8.31%**）、
  2024 段 **-7.8%**（单跑 **+29.29%**）；
- 机制：4 个槽位被**长持亏损仓占死**——威高骨科 -30.1%（持 268 天）、古井贡酒 -39.2%、
  振邦智能 -33.6%、三德科技 -39.1%（持有 400~585 天），年换手仅 6~8 笔；
  而空仓起步的窗口可以直接买当期最强形态股 → **窗口制指标系统性偏乐观**。
- 交叉验证环境可信：momentum 同区间 **+63.42%**（文档基线 +66.85%），同一台机、同一数据。

**对既有结论的修正**：CHANGELOG 里 aigu「完整周期 +67.86%」与 AGENTS.md「全程 +44.74%」
是**可复现性修复前**的数字，当前不可复现（对端自己的口径切换前重跑也是 +4.87%）。
5/5 窗口结论仍可复现（本轮四份窗口数字与切换前逐项相同，基准已列在下方）。

**建议**：以**连续运行**作为主指标重调退出逻辑。此前"无硬止损（hardStop=false）/无时间
止损"的结论是在窗口制指标上得出的——而连续口径下恰恰是长持亏损仓拖垮复利。
历史 `+67.86%` 那版很可能带着更紧的退出（时间止损等），后来因窗口指标变差被移除。

### 本轮最终验证数字（合并后代码 + 对齐口径 + 重算因子）

| 窗口 | 收益 | 夏普 | 最大回撤 | 交易 | 胜率 | 基准 |
|------|------|------|---------|------|------|------|
| 2022Q4 | +10.21% | 1.36 | 8.74% | 2 | 100% | +2.63% |
| 2023 | +8.31% | 0.45 | 14.95% | 5 | 100% | -7.42% |
| 2024 | +29.29% | 1.01 | 23.69% | 12 | 66.7% | +5.46% |
| 2025 | +20.60% | 0.82 | 14.39% | 8 | 87.5% | +30.39% |
| 2026 | +9.05% | 0.44 | 32.06% | 12 | 66.7% | -0.88% |
| **连续 2022-10→2026-10** | **+11.39%** | **0.11** | **34.33%** | **34** | **55.9%** | **+17.96%** |

全量测试 337 项 0 失败（Data 127 / Quant 116 / Analyst 29 / App 65，跳过 2）。

---

## 复权因子口径真正落地：修复 + 全市场重推 + 因子重算（2026-10-16）

上一节的核验发现"声称的重推未落到数据上"。本轮把三个缺陷全部修掉，**重跑全市场
重推与因子预计算**，并在新口径上复验 5 窗口基线。

### 修复（`3542331`）

| 缺陷 | 修复 |
|------|------|
| 幅度源为空 → 静默退化为旧口径（跑完 0 异常 0 变化） | `AdjFactorBuilder.buildDetailed` 显式返回 `MergeResult(points, fallback, reason)`；`rebuildOne` 计 `degraded` 并 WARN，退化率 >20% 时 ERROR 告警；`build()` 保留为兼容入口 |
| 口径双写（实时采集 + 回填各自用旧口径覆盖写盘） | `TencentFqKLineAdapter.refreshFactors` 与 `DataBackfillService.refreshFactors` 均改为委托 `AdjFactorRebuildService.rebuildOne` —— **复权因子只有一条写入路径** |
| 健全性闸门退回旧口径无日志 | WARN 输出点数与单调性，且由 `MergeResult` 上报计数 |

配套：`AdjFactorStore.buildFromDividends` 标注为旧口径（保留作退路与对照）；
术语纠正（幅度源是新浪，腾讯 qfq 因负价格弃用）；`DataModule` 重复 import；
`DataBackfillService` 两个死字段清理。回归测试 +3（幅度源为空必标记退化 / 健康合并
不得误标 / 闸门拦截必须标记），`AdjFactorBuilderTest` 10 项全通过。

### 全市场重推结果（`POST /api/data/backfill?phases=adjfactor`，约 50 分钟）

```
扫描 5532 / 更新 3218 / 退化 7(0.13%) / 失败 0
复权因子文件 4978 → 5452 个（+474 只此前完全没有复权因子 → 其 K 线从未做除权调整）
变化点总数 37509 → 58820 (+57%)  ← 东财漏记、幅度源捕获的事件被补回
```

- 全量审计：5452 个文件**全部**单调不减且 ≤60 点（0 非单调 / 0 超限 / 0 解析失败）
- 抽样复验（真实代码 + 真实数据源重算，12 只）：**12/12 磁盘 == 合并口径**（含茅台
  29 点、五粮液 30 点、平安 39 点——重推前全部停在旧口径 14/14/24）
- 实时路径端到端验证：`POST /api/data/collect?code=600176` 后 `CN/600176.bin` 被
  live 改写（13:44→17:34），而复权因子文件 **md5/mtime 完全未变**——旧代码此处会
  重写回 14 点旧口径

### 因子重算 + 基线复验（新口径）

`POST /api/precompute/factor` + `/api/precompute/tech`，2021-01-01 → 2026-10-16
（各约 17 分钟，709 万行）。评分磁盘缓存为空且版本含数据指纹，无污染。

| 窗口 | 旧口径 | **新口径** | 交易 |
|------|--------|-----------|------|
| 2022Q4 | +10.21% / 1.36 | **+10.21% / 1.36** | 2 |
| 2023 | +8.36% / 0.46 | **+8.31% / 0.45** | 5 |
| 2024 | +29.30% / 1.01 | **+29.29% / 1.01** | 12 |
| 2025 | +20.63% / 0.82 | **+20.60% / 0.82** | 8 |
| 2026 | +9.07% / 0.44 | **+9.05% / 0.44** | 12 |

**5/5 依然全部盈利**，各项差异 ≤0.05pp——口径修正是"更准"而非"更赚"，说明基线
不是旧口径偏差的产物。跨口径数字不可直接对比（见 AGENTS.md），此处仅作稳健性核对。

### 遗留项（0.13%，已可见、无需紧急处理）

7 只退化为单源口径（仍写盘，但口径等于旧东财推导）：`600664` `600884` `000789`
`600883` `600052` `000887`（健全性闸门：新浪序列存在"向上断点"——600664 在
2001-07-31 倍率 0.991、000887 在 2007-03-30 倍率 0.327，属上游序列口径断点/噪声）；
`689009`（CDR，新浪无覆盖，幅度源为空）。

**关键性质**：区间倍率 <1 的"向上断点"只要参与合并必然使累计因子非单调 → 必然触发
闸门 → 必然上报，**不存在静默写入坏序列的路径**。这 6 只股票的旧口径影响有限：其
断点均在 2016 年前，而前复权以最新日为锚，窗口外事件在窗口内近似抵消。

---

## 复权因子"静默无效"三层缺陷修复 + 合并口径真正落盘（2026-10-16）

上一节核验发现：全市场重推看似成功（5532/5532、0 异常），磁盘却仍是纯东财口径。
本次修掉三层成因，并**真正把合并口径写到数据上**（`AdjFactorBuilder`：东财事件全集 ×
新浪 qfq 区间倍率）。

### 修复清单

| # | 缺陷（核验报告编号） | 修复 |
|---|--------------------|------|
| 1 | `SinaAdjFactorClient.parse()` 响应异常时返回空列表（仅 WARN）→ 合并缺幅度依据 → 退化为纯东财 → 与磁盘同内容 → `samePoints` 判"无变化" → 不写盘、不计异常 | 非 qfq.js 载荷**抛 IOException**（合法空响应 `{"total":0,"data":[]}` 仍返空列表）；重推遇"东财有分红、幅度源无数据"记 `skipped` 并**不写盘** |
| 2 | 实时采集路径 `TencentFqKLineAdapter.refreshFactors` 仍走旧口径 `AdjFactorStore.buildFromDividends`，每次抓 K 线 `save()` 覆盖 → 即使重推成功也会被静默回退 | 该路径改走同一 `AdjFactorBuilder`；幅度源不可用或闸门拦下时**不写盘**（保留现有因子）+ WARN |
| 3 | 健全性闸门"退回旧口径"静默，外部无法区分"合并成功"与"整体退回" | 新增 `AdjFactorBuilder.buildDetailed()` → `Result(points, mergedTrusted, note)`；生产路径一律**不写退路口径**；`:rebuild` 统计新增 `skipped/fallback`，`changed==0` 输出 WARN |
| 4 | 回填阶段忽略 `rebuildOne` 返回值 → "5532/5532、0 错误"可以对应"0 变化" | `backfillAdjFactor` 把 failed/skipped/fallback 冒泡为 phase 错误（连续 8 次触发阶段中止） |

附带清理：`DataModule` 重复 import `ValuationCache`；`AdjFactorBuilder` /
`AdjFactorRebuildService` 文档里"腾讯幅度"改为实际使用的"新浪 qfq"（`matchTencent`
→ `matchMagnitude`）；`AdjFactorStore.buildFromDividends` 文档标注为<b>旧口径退路</b>、
`AdjFactorStore.samePoints()` 提为共享工具（重推与实时路径共用）。

### 落盘验证（全市场重推，并发 6，206s）

```
updated=741 unchanged=4704 noData=76 skippedNoMagnitude=1 fallback=10 failed=0
```

- 抽样（与核验报告逐项对上）：茅台 14→29、五粮液 14→30、平安 24→39、兖矿 16→34 个变化点；
- 交叉验证器 60 只抽样对账：**修复前 2 处分歧（300723 偏 0.60%、688503 偏 1.37%）→ 修复后 0 处**；
- 11 只未落盘（现已被显式告警，不再静默）：10 只合并序列非单调（闸门拦下，保留原口径）、
  1 只（689009）幅度源无数据 —— 待人工复核；
- 只有 13% 的股票口径发生变化：多数个股东财派息金额与交易所口径一致，两法结果逐点相同。

### 口径变更后的基线（重推 → 重跑预计算 → 重跑回测）

复权口径变了 ⇒ 历史回测数字**不可与该节之前的任何数字对比**（AGENTS.md「跨数据口径不可比」）。
重跑（2022-10-01 → 2026-10-16，975 周期）：

| 策略 | 口径切换前 | 口径切换后 | 变化 |
|------|-----------|-----------|------|
| momentum | +66.85% / 夏普 0.53 / 回撤 -29.36% | +66.85% / 0.53 / -29.36% | 无（选股未踩到变动的 13% 股票） |
| value | +50.76% / 0.48 / -21.69% | +50.02% / 0.48 / -21.69% | -0.74pp |
| garp | +28.87% / 0.31 / -20.73% | +29.17% / 0.32 / -20.73% | +0.30pp |
| aigu | +4.87% / 0.07 / -32.66% | +5.05% / 0.07 / -32.66% | +0.18pp |

影响面符合预期：只有 13% 的个股口径变化，且前复权序列在最新点为 1.0（等比缩放），
故以"同期比值"为主的动量/形态因子几乎不受影响，价值类因子受微幅价格水平变化影响。

## 逐日采集数据源接入因子引擎（2026-10-16）

一致预期 / 两融 / 估值历史三路**逐日采集**缓存接入因子引擎（5 个新因子）；
同时修掉一个让回测在 2026-10-07 直接中断的交易日历缺口。
新因子**权重 0**（历史覆盖不足，定权结论见末节）。

### 新增因子（`FactorEngine.computeConsensus` / `computeValuationPercentile`）

| 因子 | 数据源 | 计算 | 归一化 | 语义 |
|------|--------|------|--------|------|
| `EXPECT_PEG` | 一致预期 | 次年预期PE ÷ 明年EPS增速(%) | `peg/3×100` | 越高越贵（与 `PEG` 同口径） |
| `EXPECT_REVISION` | 一致预期 | 同财年 EPS 预测 vs 20 日前变化率 | `(rev+5)/10×100` | 越高=上修越多 |
| `MARGIN_NET_BUY` | 两融 | 融资净买入 5 日累计(亿) | `(x+5)/10×100`（±5亿） | 越高=杠杆资金流入 |
| `MARGIN_BAL_RATIO` | 两融 | 融资余额 ÷ 流通市值(%) | `ratio/5×100` | 越高=杠杆越拥挤 |
| `PE_PCTL` | 估值历史 | PE-TTM 在自身历史窗口的分位 | 分位×100（≥120 样本） | 越高=相对自己越贵 |

前视防护：三路数据一律按 `date ≤ asOf` 截断取最新快照/记录；一致预期的 EPS 修正**按财年对齐**
（跨年比较会算成假的"上修"）；同日重复采集的 (date, fiscalYear) 行读取时去重
（否则"最近两财年"取到同一财年，增速恒 0，EXPECT_PEG 整体失效）。

### 回测补算跳过稀疏源（`Factor.DataDep.sparse()`）

`ScoringSignalProvider.ensureFactorsPresent` 的"H2 缺因子 → 实时补算"对打板/一致预期/两融/
估值/实时来源的因子**直接跳过**：这类源缺失是常态，补算既填不上（`compute` 仍返回
`has()==false`），又要按日期把全市场重算一遍（实测 ~7s/日期）。新因子若不跳过，
2022–2026 每个日期都会触发一次全市场重算。

### TradingCalendar：补 2026-10-07（回测中断修复）

2026 国庆连休旧表只写到 10-06，日历把 10-07 当交易日 → 回测走到该日取不到市场快照，
抛 `MarketDailyStore 未配置或缺少 2026-10-07 的快照数据` 并终止（指数 K 线显示
实际复市日为 10-08）。补上该假日后回测正常跑完；同日因子行不再重算（975 个交易日）。

### 定权：暂不启用（非零权重会稀释评分）

- 数据起点：一致预期 2026-10-09、两融 2026-08-13、估值分位 2024-09-18
  （≥120 样本门槛 ⇒ 约 2025-03 中旬起有效；对照实验取 2025-04 起）。
- `StockFactors.score()` 以 `Σ|w|` 为分母、缺失因子按中性 50 参与 → 在无数据的历史日期给非零权重
  只会把分数拉向 50（稀释），等于让未经回测验证的权重在长窗口里生效。
- 做法：`GarpStrategyDef` / `ValueStrategyDef` / `MomentumStrategyDef` 登记为 0（待激活），
  自检提示"覆盖不足"；待覆盖 ≥95% 回测窗口后再定权。

### 回测对照（2022-10-01 → 2026-10-16，975 周期）

生产权重（新因子 0 权重）：

| 策略 | 总收益 | 夏普 | 最大回撤 | 胜率 | 交易数 |
|------|--------|------|---------|------|-------|
| momentum | +66.85% | 0.53 | -29.36% | 50.3% | — |
| value | +50.76% | 0.48 | -21.69% | 62.5% | 16 |
| garp | +28.87% | 0.31 | -20.73% | 55.6% | — |
| aigu | +4.87% | 0.07 | -32.66% | 59.5% | — |

（跨数据口径的数字不可直接对比：复权因子先后在 2026-10-15、2026-10-16 两轮重推，
口径切换后的基线见上一节。）

PE_PCTL 实验（garp -0.05 / value -0.08）：

| 区间 | 策略 | PE_PCTL=0（生产） | PE_PCTL 启用 | 结论 |
|------|------|------------------|-------------|------|
| 全程 2022-10→2026-10 | value | +50.76% / 夏普 0.48 / 回撤 -21.69% | +63.17% / 0.59 / -16.29% | "看起来"大幅改善 |
| 全程 2022-10→2026-10 | garp | +28.87% / 0.31 / -20.73% | +62.39% / 0.64 / -14.83% | 同上 |
| **有效覆盖 2025-04→2026-10** | value | +42.66% / 夏普 1.11 | +42.54% / 1.11 | **中性** |
| **有效覆盖 2025-04→2026-10** | garp | +10.40% / 夏普 0.32 | +0.35% / -0.02 | **明显变差** |

**结论：不采纳非零权重。** 全程的"改善"来自 2025-03 之前 PE_PCTL 无数据时的评分稀释
（缺失按中性 50 参与、仍计入 Σ|w| → 仓位/选股被改写），把因子真实覆盖区间的对照拉出来看，
value 中性、garp 明显变差 —— 稀释带来的收益不是因子 alpha。

**激活条件**：任一新因子的历史覆盖 ≥95% 回测窗口后，用同窗口对照实验定权；
在此之前保持 0 权重（自检会提示覆盖不足）。
## 远端数据层增强合并与口径核验（2026-10-16）

快进合并远端 4 个提交（`47ce4f9` LLM HttpClient 半死连接修复 / `39b6365`+`0b7abe5`
复权因子双源合并重推 / `190bdc2` 估值历史采集），与本地艾古工作**零文件重合**，
无冲突。合并后 2023/2024 两窗口回测逐项复现（+8.36%/5 笔、+29.30%/12 笔），
**我方 5/5 基线不受影响**。

### 核验发现：声称的"全市场复权因子重推"未落到数据上

用真实代码 + 真实数据源在内存中重算（只读，不写盘）比对磁盘，15 只抽样中
**凡"合并口径 ≠ 旧东财口径"的样本（8/8，覆盖 15/16/17/18 点四个写入批次）
磁盘全部等于旧东财口径**：

| 样本 | 磁盘 | 合并口径重算 | 旧东财口径 |
|------|------|-------------|-----------|
| 600519 茅台 | 14 点 | 29 点 | 14 点 |
| 000858 五粮液 | 14 点 | 30 点 | 14 点 |
| 601318 中国平安 | 24 点 | 39 点 | 24 点 |
| 600478 | 3 点 | 10 点 | 3 点 |

提交声称"5532/5532 重推完成、0 异常""60 只抽样对账 0 分歧"，但重推后**无任何
文件为今日 mtime**，且本地验证器实测报出 2 处分歧（300723 偏 0.60%、
688503 偏 1.37%）。三个缺陷叠加造成"静默无效"：

1. **幅度源静默降级**：`SinaAdjFactorClient.parse()` 在响应体异常时返回空列表
   （仅 WARN）。`magnitude` 为空 → `AdjFactorBuilder` 退化为纯东财口径 →
   与磁盘同内容 → `samePoints` 判"无变化" → 不写盘、不计异常。全市场跑完
   可以 0 异常而 0 变化。
2. **口径双写不一致**（结构性，比 1 更严重）：实时采集路径
   `TencentFqKLineAdapter.refreshFactors` 仍用旧的 `AdjFactorStore.buildFromDividends`
   （纯东财），且**每次实时抓 K 线都会 `save()` 覆盖**。即便重推成功，后续
   任意一次实时采集都会把该股复权因子静默回退到旧口径。
3. 健全性闸门的"退回旧口径"是静默的，外部无法区分"合并成功"与"整体退回"。

结论：复权因子口径**实际仍是旧东财口径**（故我方基线仍可比），远端承诺的
口径升级尚未生效。修复方向：① 幅度源为空而分红非空时判为异常而非"无变化"；
② 实时路径改走同一合并推导（或至少不要用旧口径覆盖）；③ 重推结束输出
changed/unchanged/noData 明细，changed==0 时告警。附带小瑕疵：`DataModule`
重复 import `ValuationCache`（两行相同）；`AdjFactorRebuildService` javadoc 仍写
"腾讯幅度"而代码已改用新浪。

**→ 上述三点已全部修复，并完成全市场重推与因子重算，见上一节。**

---

## 艾古策略形态标准重建（2026-10-10）

艾古策略由"排名挑前 N"改为"艾古量价形态五条件合取"，**完整周期收益 +0.81% → +67.86%**。

### 核心变更（`AiguStrategy.matchesAiguPattern`）

| 条件 | 阈值 | 实测依据（4978 只，2026-09-28） |
|------|------|--------------------------|
| 综合分 `aiguScore` | ≥50（弱势区 55） | 单条件放过 58.6%；门 44 形同虚设（放过 86.6%） |
| 多头逆击 `counterStrike` | ≥50 | 仅 9.1% 通过，最强过滤器 |
| 无空头杀伤 `bearStrike` | ≤30 | 50=既无趋势也无出击 |
| 路线图位置 `roadmapStage` | 15-80 | 排除出货(0)/退潮(5)与主升末段 |
| 质量底线 `fundamentalScore` | ≥60 | 40 放过未盈利科创板小盘（2026 实证单笔亏 -29%~-77%） |

合取后 4978 只中仅 29 只（0.58%）通过；对 `holdCount≤4` 足够——凑不齐就不开仓，`PortfolioConstruction` 只从 `intent.buys` 建仓，自然空仓。

### 关键修正：熊市门槛不再降低

旧实现熊市区 `gate = Math.min(entryGate, 30)`，比常态 44**更宽松**——"降低门槛换更多试错"正是 2024-02 微盘股崩盘期开仓亏损的根因（恒银科技 -53.6%、川大智胜 -56.9%）。新实现弱势区门槛升至 55，与"形态派不管牛熊，无标的即空仓"一致。

### 验证（三区间全胜）

| 区间 | 旧策略 | 中间态（质量底线 40） | 终态（质量底线 60） |
|------|--------|-------------------|-------------------|
| 完整周期 2022-10~2026-09 | +0.81% | +32.55% | **+67.86%** |
| 2024-01~2026-09 | -1.50% | +6.30% | **+78.26%** |
| 2025-01~2026-09 | +42.69% | -8.10% | **+27.93%** |

夏普 0.00/0.01/0.82 → 0.64/0.91/0.57；最大回撤 28.86%/29.24%/22.52% → 29.53%/28.45%/29.16%。

### 已否决的改动（均有回测实证，避免重复试错）

- `scoreFloor` 40→45：+42.69% → +6.96%（截断主升浪）
- `BEAR_EXIT` 60→50：交易数 22→529 笔（反复"卖出→买入→止损"死循环）
- 放量不涨退出（量比≥1.5 且涨幅<1%）：+42.69% → +18.09%（震荡市误杀）
- `maxHolding=150` 时间止损：+42.69% → +17.25%（截断长期盈利仓）
- 无人区退出（≥250 天且阶段<40）：当前区间 no-op，保留为长周期安全网

### 仓位配置对照实验（完整周期 2022-10~2026-09，总仓位均设计为可比）

| 配置 | 总收益 | 夏普 | 最大回撤 | 交易数 | 累计贡献 |
|------|--------|------|---------|--------|---------|
| **4 仓 × 20%（采用）** | **+67.86%** | **0.64** | 29.53% | 41 | +75.1% |
| 3 仓 × 30%（集中） | +34.79% | 0.33 | 40.97% | 30 | +39.5% |
| 5 仓 × 16%（广度，总仓位仍 80%） | +32.42% | 0.34 | 32.47% | 49 | +43.6% |

**集中方向失败**（-33.07pp）：单只赢家贡献仅放大 1.17 倍（非理论 1.5 倍，受现金约束），
但 `holdCount` 4→3 漏掉 4 只爆发股——维宏股份 +11.6%、康缘药业 +9.7%、
新易盛 +9.7%、盐津铺子 +8.0%，合计 +39.0%，几乎精确解释 -35.6pp 差距；
拖累端反而放大（三德科技 -10.7%→-12.5%），槽位少使换股频率降 27%（41→30 笔），垃圾持仓拿更久。

**广度方向同样失败**（-35.44pp）：5 槽确实捞回了集中组漏掉的票（维宏/康缘/新易盛），
但单位权重稀释（16%/20%=0.8）使 TOP 赢家贡献缩水——大中矿业两笔合计
+28.3% → +17.9%。稀疏爆发股的贡献高度集中（大中矿业一只占总贡献 38%），
稀释头名的代价大于增加一个边际槽位的收益。

**结论**：该策略收益引擎是"以足够权重抓到多个稀疏爆发股"，不是单一下重注，
也不是单纯铺广度。4×20 同时满足两条件，是真局部最优；27.5% 闲置现金是
形态标准的必要机会成本，也是把回撤压在 29.53% 的原因，不是待修复的缺陷。

### 候选池扩容失败：扩池不是"多给选项"，而是"重排队列"（2026-10）

必要池（bearStrike≤30 + roadmapStage 15-80 + fund≥60）有 39 只，
当前形态标准只用上 11 只，"浪费"的 28 只看似可回收。加入路径B
横盘蓄势确认（`consolZone≥20`）后候选池 11→19 只（+73%），实测：

| 版本 | 候选池 | 总收益 | 累计贡献 | 交易股票数 |
|------|--------|--------|---------|-----------|
| 路径A 单一确认（采用） | 11 | **+67.86%** | +75.1% | 32 |
| A+B 双路径 | 19 | +28.17% | +34.5% | 27 |

**根因**：`ctx.ranked()` 按 aiguScore 降序，买入循环只取前 `targetCount×2`（=8）个
候选。路径B 的横盘蓄势股 aiguScore 高达 60-71（博杰股份 71、铂科新材 70、
深南电路 70），把 aigu 较低但已确认的路径A 股票挤出队列——大中矿业
（基线贡献 +31.6%，占总贡献 42%）在双路径后**完全消失**，交易股票数反而从 32 降到 27。

**结论**：槽位有限 + 排序选择下，扩容候选池会重排谁被选中。未确认的蓄势票
aigu 分高、排序靠前，会系统性顶掉已确认的突破票。要扩池必须先改选择机制
（如按确认强度而非 aiguScore 排序，或给路径A 优先级），否则单纯放宽条件必然负优化。

**顺带暴露的单名依赖**：大中矿业一只股票占总贡献 42%（+31.6%/+75.1%）。
剔除它策略约为 +36%。这是该策略的真实风险特征——稀疏爆发股的命中主导收益，
回测收益有相当部分来自少量单名爆发，不应把 +67.86% 当作可稳定复现的期望。

### 分周期稳定性验证（2026-10，评估方法由"总收益"改为"跨周期一致性"）

因策略带彩票性质（单名占总贡献 42%），**高总收益不等于最优**。改用分窗口
盈利一致性作为主指标，把形态门临时关闭（等价旧策略 aiguScore≥44 &
counterStrike≥40）做同窗口对照：

| 窗口 | 旧策略（无形态门） | 新策略（形态五条件） |
|------|------------------|-------------------|
| 2022Q4 熊市尾 | +5.49% / 夏普1.03 | **+10.21% / 夏普1.36** |
| 2023 震荡熊 | **-9.40%** / -0.43 | **+7.34%** / +0.40 |
| 2024 先跌后涨 | **-22.21%** / -0.87 | **+16.73%** / +0.64 |
| 2025 牛市 | +42.12% / 1.30 | +20.63% / +0.82 |
| 2026 前九月 | **-18.63%** / -1.13 | **+9.07%** / +0.44 |
| **盈利窗口** | **2 / 5** | **5 / 5** |

**结论**：形态门的价值不在抬高峰值，而在**把彩票压成稳定器**。旧策略的
完整周期 +0.81% 靠 2025 单年 +42.12% 抵消 -9.4%/-22.2%/-18.6% 三个亏损年，
纯属押注；新策略无一年超过 +21%，但也没有亏损年，5/5 全正。

代价：放弃了 2025 年的爆发（+42.12%→+20.63%），2026 年回撤 22%→32%。
这是"用峰值换确定性"的自觉取舍——对有彩票性质的策略，这是正确方向。

**方法论沉淀**：此后评估该策略一律以"分窗口盈利一致性 + 各窗口夏普是否为正"
为主指标，完整周期总收益仅作参考（会被单名与单年主导）。

### 放宽方向全面验证（稳态 H2，2026-10-15）

对形态五条件的每一项单独放宽，全部破坏 5/5 一致性：

| 变体 | 盈利窗口 | 收益带 | 判定 |
|------|---------|--------|------|
| **基线 fund60/cs50/bs30/rm15-80（采用）** | **5/5** | +7.34~+29.30 | ✅ |
| fund ≥ 55 | 1/5 | -6.93 ~ +6.54 | ❌ 稳定性崩坏 |
| counterStrike ≥ 45 | 4/5 | -2.33 ~ +47.34 | ❌ 2026 转负 |
| bearStrike ≤ 40 | 4/5 | -7.45 ~ +26.59 | ❌ 2022Q4 转负 |

两个"差一点"的变体都说明同一件事：放宽任一条件都能在某些窗口换来更高收益
（cs≥45 让 2024 达 +47.34%、bs≤40 让 2025/2026 达 +26.6%/+18.2%），
但必然以另一个窗口转负为代价。**五条件缺一不可，当前配置是稳健最优点，
不是收益最优点**——这是本轮验证的核心结论。

### 已发现的回测可重现性缺陷（2026-10-15 已修复）

`ScoringSignalProvider.ensureFactorsPresent` 在 H2 缺因子时实时补算并回写 H2。
首个回测跑的是"H2 旧值 + 实时补算值"混合态，后续回测读回写后的 H2 值，
导致同一参数结果不同：2024 窗口首跑 +16.73%（9 笔）→ 稳态 +29.30%（12 笔）。
连续两次稳态运行结果完全一致（+29.30%/12 笔），故上文对比均取稳态值，
但**首跑数据不可信**。建议：回测前强制校验因子完备性，缺失即报错而非静默补算。

**修复**（`ScoringSignalProvider`）：三层缺陷叠加——①补算结果 `upsertFactors`
回写 H2（污染持久状态）；②`attemptedThisRun`/`permanentlyMissing` 跨日期累积，
使同一回测内先处理的日期有补算值、后处理的日期没有，结果依赖日期处理顺序；
③`freshCopy()` 把上述状态传染给副本。现改为：**只补内存绝不落库、每个日期独立
判定无跨日期状态**，并附 Loud 警告指引跑 `fa precompute` 对齐。
验证：冷启动连跑两次结果逐项一致（2024 +29.30%/12笔、2023 +8.36%/5笔），
H2 回写次数归零。

修复后 5/5 基线（可重现，替代上方受污染的旧数）：
2022Q4 +10.21% / 2023 +8.36% / 2024 +29.30% / 2025 +20.63% / 2026 +9.07%。
上方对比表中 2023（+7.34%）为污染态旧值，结论（5/5 vs 2/5）不受影响。

## freeway 1.5.6 适配（2026-09-28）

- **版本号 1.5.5 → 1.5.6**：根 POM 的 `freeway-parent` parent 与 `freeway.version`（`freeway-commons/ioc/http/boot/flow/db` 经 `dependencyManagement` 统一继承，无残留）。
- **`AppConfig.keys()` 上报**：1.5.6 新增 `UnknownKeysHook`（启动期对无人读取的 `freeway.*` 键一次 WARN），键宇宙取自 `AppConfig.keys()`；`AgentConfigLoader` 实现该方法——标准级联（files/CLI/env）与三层地板（config.json / API key 补齐 / H2-CORS 内嵌默认值）键名并集。未上报会让整应用的未知键检查静默失效。新增 `AgentConfigLoaderTest.reportsDeclaredKeysForUnknownKeyCheck` 钉住。
- **其余破坏性变更零命中**：`ModuleNode` 移入 `ioc.internal`、`AppBuilder` 消融进 `FreewayApp`、`FreewayApp.run(String[])`/`Container.moduleTree()`/`HttpConfigKeys`/`DbConfigKeys` 删除——本仓均未使用；`AgentApp` 的 `FreewayApp.create(...).config(...).start()` 链在新 API 原样保留；db/http/log 配置键字面量未改名。
- **验证**：主+测试代码零改动编译通过；`AgentConfigLoaderTest` 4 例 + `MetricsCollectorTest` 5 例绿；一次性启动冒烟（`FreewayApp` + `DbModule` + `HttpModule` + 故意写错的 `freeway.db.urll`）确认启动成功且 hook 精确提示 `did you mean 'freeway.db.url'`（冒烟用例已删）。

## freeway 1.5.3-SNAPSHOT — flow v3 适配（2026-09-18）

- **marker 注册表迁出框架**：引擎侧 `markerIndex()/register(TaskComponent)/addInterceptor` 与 `@FlowMarker`、`!marker` 词汇在 1.5.3 删除（任务词汇表封闭：`@name`/`#graphId`/内联组件；引擎加载后不可变）。新增应用侧 handler 表 **`TaskGraphDriver`**（implements `FlowDriver` + 虚线程 executor，贡献为 `"default"` 驱动）——注册时机与动态性不变（轮数仍随 `DIAGNOSIS_DEBATE_ROUNDS/DIAGNOSIS_RISK_ROUNDS` 在 `GraphSetup.ensureReady()` 装配），重名注册从静默覆盖改为响亮拒绝。
- **图 `stock-diagnosis.json` 词汇迁移**：`version 2→3`，30 处 `!name` 任务 → `@name`；4 个并行节点显式声明 `join: "shared"`——1.5.3 默认 `merge`（分支写隔离 + 写写冲突检测），本图分析师/辩论分支在 `KEY.error` 等失败路径共享键，保行为优先；按 fork 逐项切 merge 列入后续项。
- **拦截器装配前移**：`DiagnosisInterceptor` 从运行期 `engine.addInterceptor` 改为 `AnalysisModule` bind 期贡献 `Extension<FlowInterceptor>`（v3 成链即冻结）。
- **删 `FlowContainer`/迟到注入死链**：`ContainerLateFlowDriver`（子类 + `analysis.flowcontainer` 钩子回注容器——旧图全 `!marker`，该 `@bean` 路径从未真正生效）与其 RuntimeHook 一并删除；确需容器解析时 1.5.3 的 `FlowDriverDefault` 构造器直收 `Container`，无适配缝。
- **拦截器运行时校验适配**：`task.isMarkerRef()/markerNames()` → `isComponentRef() + substring(1)`（多标记交集匹配删除，图内本为单名）。
- **版本号 0.1.3 → 0.1.5**：根 POM + 5 子模块、CLI `@Command(version)`、前端
  package.json/lock、文档版本头（`docs/deployment.md` 框架版本头同步 1.5.3-SNAPSHOT）。
- **验证**：1.5.3 核心 `mvn install`；jujin-agent 全量编译 + 303 测试绿（排除 `BaiduKLineClientTest`，其 403 风控为已记录外部问题）；`DiagnosisPipelineAssemblyTest` 真实容器走通 v3 装配（driver 覆盖、handler 表、图校验、契约校验）。

## v0.1.8 — 全面审计实施（2026-09-18）

按审计清单逐批修复（P0/P1 为主；全量 311 测试绿 + vue-tsc 干净，BaiduKLine 已知外部问题除外）：

- **P0 复权因子双实例**：`KlineStore` 改注入容器单例 `AdjFactorStore`——先读后写不再吐未复权价；撕裂半行只丢该行。新增 `AdjFactorStoreTest` 两例钉住。
- **调度器**：周日 `0`/`7` 修正（旧 `0 6 * * 0` 静默永不触发）；非法 cron 注册即抛（分钟/小时越界不再钳位）；任务体投虚拟线程（数小时 collect 不再头阻塞 17:00 batch）；`runNow` 非阻塞返回 `started`；`stop()` 有界 await。新增 `ScheduleManagerTest` 4 例。
- **限流统一**：`HttpExecutor` 每次尝试取令牌、规则后注册追加重建令牌桶；`EastMoneyRateLimiter` 删与网关叠乘的传输重试（最坏 6 发→各层管各层）、间隔按完成时刻起算、删未限流兜底 return；`SectorCollector.fetchHotConcepts` 从裸 `HttpURLConnection` 收编进限流器。
- **预计算并发**：`FactorPrecomputeService` 信号量双释放删除、`running` 三处 CAS；`TechPrecomputeService` writer 硬化（异常记录+有界 offer/join、死亡即整批报错）；`/api/precompute/tech` 补 409。
- **原子写**：新增 `AtomicFile`（temp+ATOMIC_MOVE+尽力 fsync）；watchlist/alert/backfill 进度/stock_info/adj 因子/AnalystCache/NodeDetailCache/MemoryFileIO/DiagnosisStoreV2 统一落盘方式；watchlist 损坏先备份 `.corrupt` 再回落默认（不再静默 reseed 演示票覆盖用户数据）、新增 `update` 单锁读改写；`StockInfoEnricher.persist` 加锁+失败 WARN；`LimitUpCache` 异步写自查重（pendingDates）。
- **失败通道**：`GraphSetup.ensureReady` 先验后注册且前移到启动钩子（失败不再以 "already registered" 永久掩盖真因）；`DataCollector` @Inject 补 EventBus（采集进度/指标事件从潜伏到工作）；backfill 熔断相位报 `stopped` 非 `done`；`ResearchManager` 工具失败不再谎报 "Unknown tool"；CompletenessGate 降级名单补 observer。
- **契约接线**：`PipelineContract.Mode` 从死代码变为配置键 `agent.pipeline.contract-mode`（boot 注入）；`DiagnosisFreshness` 增 `LOGIC_VERSION` 代际常量，并如实修正"prompt 变更自动失效"的过度承诺（需 bump）。
- **数字修正**：REL_MOMENTUM 基准腿窗口 121→120 与个股腿对齐；`industry = area()` → `industry()`；反思基准收益改 `queryIndex`（旧读个股路径恒 null，alpha≡原始收益）；`StrategyParams.defaultsFor` 用规范化插件 id；因子 JSON 写侧剔除 NaN/Inf 并 WARN 点名；SLF4J `{:.0f}` 伪占位、两处 `%.2f` 默认 Locale、`Inflater.end()` 入 finally、`StockInfoIndex` 加载 synchronized+空缓存可重试、`NodeDetailCache` 路径段净化、`SectorRSService` 缓存 COW 快照+空结果缓存、`TradingCalendar` javadoc 反语更正。
- **门控回归**：`/api/backtest/run` 入 LLM-free 名单、`/api/dag` 摘掉误门控；新增 `LlmGateTest` 双向表驱动（常驻不误伤、LLM 不漏网）。
- **前端**：ChatView markdown 先转义（XSS）、诊断终态解锁输入、卸载即关流；历史查询携带 style（旧恒查 value 桶）；通知补 `collect:failed`、重连指数退避；quotes 空列表不发请求、非 2xx 不把错误体塞数组；回测轮询连续失败中止、窗口动态近一年；设置页默认值接入消费方（M5 收尾）。
- **CLI 契约**：`fa watchlist -a` 读-改-写（旧全量覆盖=清库）；`batchTotalScored` 改读 `GET /batch/status`（旧 POST /batch/run 会重跑全市场评分）；`fa report` 直收 text/html；`profile get/update` 对齐 `InvestorProfile` 真实字段（PUT 全量 JSON 读改写）；guidance 三命令改 body `userId`；新增 `Fa.sendJson` 通道。
- **工程杂项**：rounds 默认值收敛 `KEY.DEFAULT_*`；同键 `SymbolSpec` 类型统一 Integer；data 模块删除零使用的 `freeway-http` 依赖；根 POM 声明 `skipFrontend`；cli POM 去冗余自身版本 + shade 对齐；`.npmrc` 废键、根 `auto` 杂物；`backend.sh` pkill 收窄、`fa.sh` 用 `sort -V` 选 jar（防 0.1.10 字典序错选）、`backtest.sh` 硬编码日期改当天；CLAUDE.md 三处漂移（路径/1.5.3/`FreewayApp.create`）、README 审计快照死链、`HttpModule`/`LlmGateFilter` 的 1.5.1 惰性实例化注释、本文件 v0.1.3 标题层级与重复段清扫。

- **配置完全并轨**：market 快照库从 bind 期 `ConfigBootstrap` 手造链急切建池改为 DataModule 的 `MarketDatabase` lazy provider（首用建池、`freeway.db.*` 池/凭证走容器 `SymbolSource` 级联——config 文件 tier 从此对两库统一可见、随 shutdown 关闭，且消除预热连接与启动 compact 竞争）；`DbCompactHook` 阈值、`ScheduledTasks` 5 个 cron 改容器级联读取；AppModule 的 `pool()/intConfig()/durationConfig()/parseDuration` 与 4 个 bind 期 `SymbolSpec` 删除。`ConfigBootstrap` 收窄为仅 bootstrap（容器前）消费方，javadoc 写明边界。
- **HomeView 去重**：删除不可达的批量评分/策略回测内嵌卡片及其全部脚本（AppHeader 已有 /batch /backtest 导航，独立视图为唯一事实源）。

- **CLI 整备（M4 结构项）**：`Fa` 37 个顶层命令按「诊股与报告 / 行情查询 / 自选与持仓 / 量化与回测 / 运维与系统」五组重排，`--help` 注册表与文件声明序对齐；root `run()`/`main()` 归位类首「Root 入口」；pc 共享 helpers 归入量化组尾；两块空洞大横幅（`Commands`/`NEW COMMANDS`）与零散小横幅换为五组统一横幅。行为零改动（311 测试绿 + 命令集逐名比对一致 + 冒烟通过）。

有意留观察：CLI 剩余体量（Fa 2282 行，五组已齐；单命令最大 backtest ~250 行仍内聚，无独立测试/消费方判据不外提）、幸存者偏差（需退市历史数据源，属功能）、Mootdx 服务器缓存。

---

## v0.1.3 — 诊股管线接线审计 + PM 决断纪律 + 策略全链路区分（2026-09-16）

- **键值接线全面审计与修复**（四表对照后逐项证真）:
  - 复活整体失效的 `PipelineContract` 运行时校验（`meta.task` 恒 null → `node.task().markerNames()`），上线即揪出真实破损并现场修复；告警面 63 → 2（均真阳性）
  - 消灭"哨兵洗白"通道：trader/plan/manager/assumptions/辩论/风险 的"LLM 返回成功但契约字段缺失"路径统一为**显式失败 + `error_*` 锚点**；`CompletenessGate` 期望集改由 `consumed("core:pm")` 派生（轮数硬编码消失），`DiagnosisCheckpoint` 僵尸整体删除
  - 死代码清理：`CAT_*` 六死键（改 `requireStore` 响亮失败）、38 个 prompt 死字段、reflection 字面量/私有 nv、`registeredMarkers` 双真值源、interceptor 静态 label/progress 表、辩论共识幻影机制
  - `mode` 白名单收口（medium 缓存指纹永失问题）+ 图死边删除；risk 契约短名前缀修正（每 full 12 条假缺失消失）；展示/动态键按图外消费事实豁免
- **LLM 输出可靠性**: fast 模型预算 4096→8192→**12288**（混合推理模型 reasoning 吃满顶格致正文截断，实测复现）；`PromptRules` 共用输出纪律接入全部 15+ 提示词（JSON 单对象/禁 ASCII 双引号/长度上限）；工具多轮终态要求"只回 JSON" + `reply` 回退链（散文真内容不再丢弃）
- **PM 决断纪律**（消除和稀泥输出）: 先定方向立场、**默认方向=中立裁判 netTilt**（偏离须点名证据）、HOLD 为需辩护的主动决策（必须给出触发价+事件+复评时点的翻转条件）、BUY/OVERWEIGHT↔仓位>0 一致性（`PmDecider` 代码护栏降级 hedging）、confidence 50-65 禁作默认安全区、禁"观望/谨慎"虚词。实测：同票 reasoning 从"等待观察"变为「方向：中性偏空 …翻转条件：量比≥1.5 站稳 MA10…跌破 50.65 弱势确认」
- **策略全链路区分**: 分析师/辩论/风险/中立裁判注入流派导语与评判标准（此前仅决策侧感知风格）；plan/pm 框架段**补齐 quant**（措辞从 QUANT 档案直译）；`AnalystCache` 键加风格维度——修复"当日跨流派复用首派分析师输出"的口径污染（实测 300750 双派技术面结论相反：左侧分批 vs 不接飞刀）
- **诊股报告改版**: `ReportGenerator` 现代版式（决策横幅+置信/仓位条、九节卡片、LLM 文本结构化渲染、失败哨兵红色警示块、打印适配）；`/report` 端点直读落盘文件（旧实现每次全量重跑诊断）；前端下载按钮改为独立 HTML（非 CN/失败回退 markdown）
- **版本号 0.1.2 → 0.1.3**: 根 POM + 5 子模块、CLI `@Command(version)`、前端 package.json/lock、文档版本头
- **已知外部问题**: `BaiduKLineClientTest` 因百度接口 `403 hit risk`（上游风控）持续失败，与代码无关

---

## v0.1.2 — freeway 1.5.2-SNAPSHOT 升级 + 配置链重构（2026-09-15）

---

## v0.1.2 — freeway 1.5.2-SNAPSHOT 升级 + 配置链重构（2026-09-15）

- **freeway 依赖升级**: 父 POM `freeway-parent` 1.5.1 → **1.5.2-SNAPSHOT**、freeway 依赖同步（本地安装或 Central Snapshots）
- **配置链重构**（`ConfigLoader` SPI 与 `AppConfig.snapshot()` 被框架删除）: `AgentConfigLoader` 改为直接**实现 `AppConfig`**——委托 `ConfigLoaderImpl.load` 取框架级联（cli/sysprops/env/files），config.json(25)、API key 补齐(28)、内嵌默认值(30) 做成三个更低 `order()` 的 `SymbolProvider` 地板层；"完成仅填级联所缺"从命令式 putIfAbsent 合并改为 provider 链顺序的自然语义；热重载 watcher 归 standard 级联，地板层构造期快照
- **入口适配**: `FreewayApp.of` → `create`；config 改 eager 装配，`.args()` 死路径移除（args 由 `load()` 一次性消费）
- **flow 访问器 bare 化**: `Graph.getNodes→nodes`、`Node.getId/Title/Type→id/title/type`、`getMetaAsString→metaAsString`、`TaskDesc.getMarkerNames→markerNames`、`FlowDriverDefault.getContainer→container()`（`ContainerLateFlowDriver` 覆写点同步）、`toPlantuml→toPlantUml`
- **JSON 语义适配**（类型不符从静默 null 改为抛异常）: `config.json` 的 `flatten` 改用 `get(key) instanceof JsonObject` 判别，不再靠 `getObject` 吞 null
- **其余 API 收口**: `SymbolSpec.of` 描述参删除（5 处）、`JULFileHandler` 4 参便捷构造器删除（补 `flushIntervalMs=250`，2 处）、`ErrorHandlers.defaultHandler()` → `ErrorHandler.defaults()`、`PoolConfig` 12 位置参数 → `defaults().withX()` wither 链、`DEFAULT_HEALTH_CHECK_QUERY` 常量删除
- **日志文件名**: `freeway-log.properties` → **`freeway-logging.properties`**（1.5.2 起旧名不再被读取，仅启动提示）
- **一致性打磨**: 注释与实现同步（putIfAbsent/1.3.6-SNAPSHOT 等陈旧措辞清除）、版本口径（CLAUDE.md/docs）统一
- **版本号 0.1.1 → 0.1.2**: 根 POM + 5 子模块、CLI `Fa.java @Command(version)`、前端 package.json/lock、文档版本头
- **已知外部问题**: `BaiduKLineClientTest` 因百度接口返回 `403 hit risk`（上游风控）失败，与升级无关，1.5.1 上同样复现

---

## v0.0.25 — freeway 1.5.0 升级 + 磁盘优化（2026-09-06）

- **freeway 依赖升级**: 父 POM `freeway-parent` 1.3.8 → **1.5.0**、freeway 依赖 1.3.8 → **1.5.0**（Central release）
- **API 适配**: `AppConfig.asMap()` → `AppConfig.snapshot()`（1.5.0 API 重命名）
- **H2 数据库压缩**: 手动执行 `SHUTDOWN COMPACT`，fundamentals 7.6GB → 2.2GB（-71%），market 505MB → 276MB（-45%），总计 **8.1GB → 2.5GB（节省 5.6GB）**
- **压缩阈值下调**: `agent.db.compact-threshold-mb` 默认 8192 → **4096**（4GB），更积极触发自动压缩
- **评分缓存自动清理**: 新增 `ScoringSignalProvider.cleanStaleCache()`，保存新缓存时自动清理旧版本和过期文件（默认保留 7 天），可配 `agent.cache.max-days`
- **缓存清理效果**: `outputs/batch/cache/` 从 11GB 清理至 0（9093 个缓存文件删除）
- **版本号 0.0.21 → 0.0.25**: 根 POM + 5 子模块、CLI `Fa.java @Command(version)`、前端 package.json/lock、文档版本头

### freeway 1.5.0 主要变更
- **命名规则定稿**: `XDefault` vs `XImpl` 命名规则确立——外部可替换的默认实现定名 `XDefault`，其余定名 `XImpl`
- **freeway-cloud 安全增强**: CLASS 通道入站默认拒绝、hello-first 握手
- **SymbolSource 新增 `resolve(SymbolSpec)` 默认方法**: 向后兼容，取代两段式样板
- **包结构收紧**: 内部类型可见性变更，HTTP engine 21 个类型降 package-private

---

## v0.0.21 — 艾古量化因子接入 + CLI 流式优化（2026-08-25）

- **艾古观察员接入策略级量化因子**（cec4488）：新增 `AiguQuantFactorSource`（analyst 域接口）+ `QuantAiguFactorSource`（app 域实现）——诊断域与回测域语义打通，Observer 消费与 `AiguStrategy` 同源的因子快照
- **CLI 诊股流式输出全面优化 + 审计打磨**（84bd80e）：`Fa.java`/`ApiClient.java` SSE 流式渲染重写，节点进度实时呈现
- **简化与一致性审计全修**（详见 `docs/audit-2026-08-25.md`）：LLM 门控单点化（恒注册 + `addLlm` 白名单断言）、~50 处手写错误响应收敛 `ApiException`、新增 `EnvCascade` 统一四级配置级联、调度任务体下沉 `ScheduledTasks`、默认值/常量去重、前端 localStorage 键收口、文档失真修正（README 适配器数/CLAUDE.md 降级链顺序等）

## v0.0.20 追加 — 数据源综合对比 + 字段级源组合（K 线 amount 东财补齐）（2026-08-21）

- **数据源对比结论（实证）**：K 线 OHLCV 腾讯（cred 9）最优——真实价不漂移、历史深；**腾讯/新浪均无成交额**，东财 push2his 是唯一真实 amount 源（volume 口径与腾讯完全一致 33472=33472）；公告三级互补（巨潮监管 + 财联社快讯 + 东财按股）；财务东财 datacenter 37 字段（+BS 合并）主力 + Infoway 估值补充
- **`EastMoneyKLineAmountClient`**（新增）：东财 push2his kline 拉真实成交额（fqt=0 不复权对齐真实价，分页 lmt=1000，失败返回空不阻断）
- **`KLineAmountEnricher`**（新增）：字段级合并器——K 线是数据结构，OHLCV 来自腾讯、amount 来自东财、复权因子来自东财分红；仅回填近期 120 天窗口（控制东财调用成本）；CDN 拦截时降级保留腾讯 VWAP 估算
- **链路接入**：`TencentFqKLineAdapter`（主采集）+ `DataBackfillService`（回填）写入前 enrich；周/月 K 聚合保留真实 amount 求和
- **实测**：东财 push2his 间歇 HTTP 000（CDN 封锁）时正确降级（600519 amount=4290976512 为估算值）；parse 单测覆盖东财行格式（amount 在 index 6）
- **测试**：`KLineAmountEnricherTest` 5 用例（secid 映射/近期回填/封锁降级/BarWithAmount 委托/parse 解析）

---

## v0.0.20 — 方案 A：真实价 + 复权因子表（K 线零重采）

- **架构**：`KlineStore` 改存**不复权真实价**（腾讯 day，永不漂移）；`AdjFactorStore`（`market/kline/adj/{code}.jsonl`）存标准累计复权因子变化点；读取时 `KlineStore.query` 按 `day(t)×C(t)/C(最新)` 转前复权（`queryRaw` 供真实价）。**新分红只需追加因子变化点，K 线零重采**（替代方案 C 漂移检测）
- **因子推导**：`EastMoneyDividendClient`（东财 RPT_SHAREBONUS_DET 分红送转记录）→ `f=P_pre×(1+S)/(P_pre-D)` 累乘（交易所除权参考价规则）。追加式：历史因子段稳定，新除权只追加
- **数据源对比（重大发现）**：腾讯 qfq 除权日收益失真 ~3%（600188 2023-07-17 真实 -8.67% 腾讯只显 -5.81%），累积全历史 17%——标准 A 股复权才是真实收益，旧基线（腾讯 qfq）value +205.55% 等虚高
- **全市场迁移**：5448 只 CN 日 K 重采为 day 真实价 + 4975 个因子表（`POST /api/data/collect?scope=all`，~45 分钟）；daily_chunk/因子重建
- **新基线（标准复权，真实收益）**：全程 value +60.99% / garp +38.34% / aigu -6.77% / momentum -17.86%；2025 段 value +66.81% / momentum +30.11% / aigu +24.23% / garp +17.66%
- **版本号 0.0.19 → 0.0.20**：根 POM + 5 子模块、CLI `Fa.java @Command(version)`、前端 package.json/lock、文档版本头
- **测试**：`TencentFqKLineFactorTest`（真实价除权缺口 + 标准因子重建无缺口/最新价匹配）

---

## v0.0.19 — 复权基准时效检测（方案 C）

- **`AdjustmentDriftDetector`**（data/db 新增）：前复权数据相邻交易日跳空超板上限（主板 10%/双创 20% + 1% 余量，排除停牌复牌/次新股 <60 交易日）→ 判定该股复权基准失效（旧基准历史 + 新除权价混编）
- **`DataCollector.collectDrifted()`**：检测失效股 → 定向重采腾讯前复权（全市场 5534 只检测仅 ~370ms），避免每次分红后盲目全量重采
- **调度**：每日 15:30 `collect` 任务接入 `collectDrifted`；新增 `weekly-collect`（默认周六 14:00，`agent.scheduler.weekly-collect`）定期全量重采 + 因子全量重算兜底（漏报的小比例分红）
- **测试**：`AdjustmentDriftDetectorTest` 5 用例（正常序列/除权缺口/停牌容忍/双创 20%/主板 10%）；真实数据全市场检测 0 误报
- **版本号 0.0.18 → 0.0.19**：根 POM + 5 子模块、CLI `Fa.java @Command(version)`、前端 package.json/lock、文档版本头

---

## v0.0.18 — freeway 1.3.8 正式版 + 版本号统一 + K 线前复权数据修复

- **freeway 依赖切正式版**: 父 POM `freeway-parent` 1.3.7-SNAPSHOT → **1.3.8**、freeway 依赖 1.3.8-SNAPSHOT → **1.3.8**（Central release，依赖树验证无 SNAPSHOT 残留）
- **版本号统一 0.0.17 → 0.0.18**: 根 POM + 5 子模块、CLI `Fa.java @Command(version)`、前端 package.json/lock
- 文档版本头同步（CLAUDE.md / STORAGE.md / fa-cli.md / strategy-design.md）

### K 线前复权数据修复（2026-08-20 晚，重大）
- **根因**：K 线数据混编前/后复权口径——TickFlow/Mootdx 返回不复权原始价（除权日跳空），backfill 的 mootdx 深拉直接覆盖 KlineStore，历史采集源（百度等）又混入后复权序列，导致除权股（科思/兖矿等）回测出现虚假收益（基线 aigu +156.09% 作废）
- **修复**：新增 `TencentFqKLineClient`（腾讯 `fqkline?fq=qfq` 前复权，分页至 2015）+ `TencentFqKLineAdapter`（CN 日/周/月 K **唯一持久化源**，周/月由前复权日 K 聚合）；TickFlow/Mootdx 停写 CN K 线；`DataBackfillService` 深拉改腾讯前复权优先
- **全市场重采**：5389 只 CN 日 K 前复权覆盖（`POST /api/data/collect?scope=all`，~13 分钟）；因子 + daily_chunk 重建
- **value 负收益两度失真修复**：① 退市股误选——`DefaultFilter.isStStock` 识别"退"但 `isTradeable` 只查 ST 前缀不一致，且 `ScoringSignalProvider` 对 `meta==null` 放行，退市股（退市观典 -77.7% 等）被 value 当"极度低估"抄底 → 评分预过滤 meta==null 时用股票名兜底拦截；② amount=0 致流动性误杀——腾讯 fqkline 仅返 OHLCV 无成交额，`isLiquid`（>1000万）把全市场几乎全过滤（评分池只剩 1-2 只）→ 客户端 `amount()` 用 `volume×100×VWAP` 估算（volume 为手，须 ×100）。修复后 value 全程 -5.62%→+205.55%
- **新基线（腾讯前复权 + 退市过滤 + amount 修正后）**：全程 value +205.55% / garp +44.23% / aigu +15.88% / momentum -12.11%；2025 段 aigu +89.35% / value +68.83% / garp +21.59% / momentum +19.12%

---

## v0.0.17 — 数据层优化 + 择时门控 + aigu 退出重构 + 脚本收编 bin/

### 数据层（8 项优化）
- **stock_daily_meta 写入停用**：采集链改走 daily_chunk，主库 `stock_daily_meta` 遗留空表（可 DROP）
- **AnnouncementsCache / 诊股 PE-PB 当日缓存**：同日重复请求不再 live fetch，回测/历史模式（asOfDate）由 `TopicCache.isFresh` 判定缓存可用（防未来数据泄漏）
- **当日评分复用预计算**：评分缓存 `outputs/batch/cache` 当日直接复用，批量评分/TOP10 秒回
- 快照库 `market.mv.db` 保留 `market_context`（0 行遗留）；主库 4 表 + 2 遗留空表

### 回测与策略
- **择时门控 `TimingGate`**：新仓按 timingScore 分级拦截（<45 全拦 / 45-60 缩仓25% / 60-75 缩仓50% / ≥75 放行），卖出永不拦截；**value/aigu 豁免**——momentum -6.02%→+5.13%、garp +71.70%→+124.34%（全程）
- **aigu 移除 TIME_STOP**：艾古有自己的退出时机判断（路线图出货/AIGU 反转/换股审视，平均持股 ~200 天）——全程 -3.07%→+21.97%；硬止损实验（15%/30%）负优化回退 `hardStop=false`
- **wavePosition 因子修复**：红5末升段（raw 75-90）线性降 100→40（原误 clamp 满分，药明康德案例）；牛市放宽 `bullRelax`=0（基准 000905 120日动量>15% 时不降分）——当时 aigu 全程 +156.09%（夏普 0.59）/ 2025 段 +19.48% [**注**：该数字基于混编复权口径的虚假数据，v0.0.18 已修复为腾讯前复权，见下]
- **chaseFilter 追高拦截**：近 5 日涨幅>25% 拦截，机制+测试保留，实测负优化默认关闭（=0）
- 历史因子全量重算走 `POST /api/precompute/factor`（MERGE 幂等，2022-10→2026-08 约 3.5-4 分钟）

### 脚本与工具
- 运维脚本收编 `bin/`：`jujin-agent.sh`/`.bat`（生产启停 + build/rebuild）、`backend.sh`（开发后端）、`backtest.sh`（回测运行器）、`precompute.sh`（因子重算）、`topscore.sh`（今日 TOP10）、`fa.sh`/`fa.bat`（CLI 启动器，target jar 优先 + 端口健康回退 8080）
- `agent.sh` 并入 `jujin-agent.sh` 删除；`fa.sh`/`fa.bat`/`jujin-agent.sh` 移入 `bin/`

### 基线
- **回测基线（2026-08-20，历史因子 2022-10→2026-08 重算）**：aigu +156.09% / value +131.50% / garp +76.10% / momentum +4.84%（全程）；2025 段 aigu +19.48% / garp +32.60% / value +15.50% / momentum +14.32% [**作废**：混编复权口径虚假数据，新基线见 v0.0.18]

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
