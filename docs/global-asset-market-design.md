# 全球多资产市场设计

> 状态：设计基线（2026-12-06），本轮只定方案，不改代码。
> 目标：让 `jujin-engine` 能对全球股票、大宗商品、外汇、贵金属做专业投研分析，
> 同时不破坏现有 A 股/美股/港股路径。

---

## 1. 结论与原则

### 1.1 结论

方向可行，但不能通过给 `Market` 枚举增加 `COMMODITY / FX / METAL` 实现。

现在的 `Market` 实际表示“股票市场”：

```java
enum Market { CN, US, HK }
```

它被 `StockIdentity`、`StockInfo`、`GlobalQuote`、`StockCatalogPort`、
`FundamentalsClient`、行业/概念/估值/两融等大量股票语义依赖。直接扩展会让
期货合约被迫回答 PE/PB、外汇被迫回答行业分类。

### 1.2 设计原则

```text
资产类别（AssetClass）  ≠  交易场所（Venue）  ≠  标的（Instrument）
```

1. **保留股票专用模型**：`Market`、`StockIdentity`、`StockInfo`、财报/板块端口不变。
2. **新增通用标的模型**：`InstrumentId`、`Instrument`、`BarSpec`、`InstrumentQuote`。
3. **股票先适配**：`StockIdentity → InstrumentId` 通过适配器完成，不做大爆炸迁移。
4. **数据与分析分资产**：通用量价分析共享，基本面/期限结构/carry 等各资产独立。
5. **点时可复现**：所有行情和参考数据带 `as_of`、`source`、`ingest_id`。
6. **宿主边界不变**：源协议/解析在 `engine-market`，存储/调度/entitlement 在 local/cloud。
7. **分阶段实施**：先商品期货试点，再扩 FX/贵金属，不一次铺开所有交易所。

---

## 2. 目标领域模型

### 2.1 资产类别

```java
public enum AssetClass {
    EQUITY,       // 股票
    FUTURE,       // 商品/金融期货，含期权标的
    FX,           // 外汇即期/远期
    METAL,        // 贵金属现货/期货
    RATES,        // 利率/债券（后续）
    INDEX,        // 指数（后续）
    CRYPTO        // 后续
}
```

### 2.2 交易场所

```java
public enum Venue {
    SSE, SZSE, BSE, HKEX, NASDAQ, NYSE,
    SHFE, DCE, CZCE, INE, CFFEX,
    LME, COMEX, NYMEX, LBMA, OTC
}
```

`Venue` 只表示交易/报价场所，不携带资产类别。一个场所可以支持多个资产类别。

### 2.3 标的身份

```java
public record InstrumentId(
    AssetClass assetClass,
    Venue venue,
    String symbol,
    String contract   // 期货合约月，如 "2612"；现货/股票为 null
) {
    public String canonical();
}
```

规范字符串：

```text
EQUITY:SSE:600519
EQUITY:NASDAQ:AAPL
FUTURE:SHFE:au:2612
FUTURE:SHFE:au:CONT
FX:OTC:EURUSD
METAL:LBMA:XAUUSD
```

约束：

- `canonical()` 是稳定主键，不能随显示名称变化；
- `symbol` 只表示标的根代码，不承载合约月；
- 期货单合约与连续合约必须是不同的 `InstrumentId`；
- 连续合约的 `contract` 固定为 `CONT`，具体换月规则由 `BarSpec` 表达；
- 交易代码别名放 `InstrumentAlias`，不能把别名当主键。

### 2.4 标的元数据

```java
public record Instrument(
    InstrumentId id,
    String name,
    String currency,
    String unit,              // 股、手、盎司、克、桶
    BigDecimal tickSize,
    BigDecimal lotSize,
    BigDecimal multiplier,
    LocalDate firstTradeDate,
    LocalDate lastTradeDate,
    SettlementType settlementType,
    String calendarId,
    List<TradingSession> sessions,
    AdjustmentPolicy adjustmentPolicy,
    Map<String, String> attributes
) {}
```

期货额外属性：

```text
合约乘数
最小变动价位
交割方式
最后交易日
连续合约换月规则
```

FX/贵金属额外属性：

```text
报价方向（EURUSD = 1 EUR 兑多少 USD）
单位（盎司/克/千克）
现货/期货/定盘价
```

### 2.5 标的类型

```java
public enum InstrumentKind {
    SPOT, FUTURE, CONTINUOUS, FORWARD, INDEX, ETF, PERP
}
```

建议把 `kind` 放在 `Instrument.attributes` 或独立字段中，初期用独立字段便于索引。

### 2.6 交易日历与会话

```java
public record TradingSession(
    ZoneId zone,
    LocalTime open,
    LocalTime close,
    boolean overnight,
    String label
) {}

public interface TradingCalendarPort {
    boolean isTradingDay(String calendarId, LocalDate date);
    List<TradingSession> sessions(String calendarId, LocalDate date);
}
```

不能继续复用股票 `TradingCalendar`（CN/US/HK）的假设：

- FX 24×5；
- 商品有夜盘；
- 不同交易所假期不同；
- 贵金属现货/期货交易时段不同。

---

## 3. 行情与时间序列

### 3.1 通用 Bar

现有 `KLineBar` 可保留作为股票兼容接口。新增通用 `Bar`：

```java
public record Bar(
    LocalDate date,
    Instant openTime,
    Instant closeTime,
    BigDecimal open,
    BigDecimal high,
    BigDecimal low,
    BigDecimal close,
    BigDecimal settlement,
    long volume,
    BigDecimal amount,
    Long openInterest,
    String session,
    String source,
    Instant asOf
) {}
```

`settlement` 对期货重要；`openInterest` 对商品/期货重要；FX/贵金属可为空。

### 3.2 序列规格

```java
public record BarSpec(
    BarPeriod period,
    boolean adjusted,
    AdjustmentType adjustmentType,
    RollRule rollRule,
    String session
) {}
```

```java
public enum AdjustmentType {
    NONE,              // FX/贵金属现货/原始期货
    EQUITY_FACTOR,     // 股票复权因子
    FUTURES_BACK,      // 期货后复权
    FUTURES_RATIO      // 比例复权
}

public enum RollRule {
    NONE,
    OPEN_INTEREST,
    VOLUME,
    FIXED_DAYS_BEFORE_EXPIRY,
    CALENDAR
}
```

规则：

- 股票复权、期货换月、FX 不复权必须显式表达；
- 连续合约不能用“默认复权”隐式行为；
- `BarSpec` 参与查询主键/缓存键，避免同一接口返回不同口径的数据；
- 每次调整/换月规则变更都要版本化。

### 3.3 报价

```java
public record InstrumentQuote(
    InstrumentId id,
    BigDecimal bid,
    BigDecimal ask,
    BigDecimal last,
    BigDecimal previousClose,
    BigDecimal open,
    BigDecimal high,
    BigDecimal low,
    Long volume,
    Long openInterest,
    String currency,
    Instant timestamp,
    String source,
    boolean delayed
) {}
```

现有 `GlobalQuote` 保留给股票；不要让期货/FX 复用 PE/PB/市值字段。

---

## 4. 端口设计

### 4.1 新通用端口

```java
public interface InstrumentCatalogPort {
    Optional<Instrument> find(InstrumentId id);
    List<Instrument> search(String query, AssetClass assetClass, int limit);
    List<Instrument> list(AssetClass assetClass);
}

public interface PriceSeriesPort {
    List<Bar> bars(InstrumentId id, BarSpec spec, Instant from, Instant to);
}

public interface InstrumentQuotePort {
    InstrumentQuote latest(InstrumentId id);
    Map<InstrumentId, InstrumentQuote> latestBatch(List<InstrumentId> ids);
}

public interface CurvePort {
    List<CurvePoint> curve(InstrumentId continuousId, LocalDate asOf);
}
```

### 4.2 资产专属端口

```text
FundamentalPort       股票（保留）
SectorPort            股票（保留）
CommodityInventoryPort
CommodityPositioningPort
FxCarryPort
MetalHoldingPort
MacroSeriesPort
```

原则：

- 通用量价用新端口；
- 股票基本面/行业/估值继续用旧端口；
- 商品/FX/贵金属不强行实现股票端口；
- 所有端口只依赖 `engine-model` / `engine-ports`，不依赖宿主存储。

### 4.3 股票兼容适配

```text
StockCatalogPort → InstrumentCatalogPort 适配器
KlineReadPort    → PriceSeriesPort 适配器
LatestQuotePort  → InstrumentQuotePort 适配器
```

现有股票调用方可以暂时继续用旧端口；新资产只走新端口。

---

## 5. engine-market 目标结构

先按包分层，不立即拆 Maven 模块；等资产类别稳定后再评估是否拆 module。

```text
engine-market/
  instrument/
    AssetClass
    Venue
    InstrumentId
    Instrument
    InstrumentAlias
    TradingCalendar
    TradingSession

  series/
    Bar
    BarSpec
    PriceSeriesPort
    InstrumentQuotePort

  equity/
    StockIdentity 适配
    财报 / 行业 / 概念 / 估值 / 复权

  commodity/
    ContractChain
    ContinuousSeries
    CurvePoint
    Basis
    Inventory
    Positioning
    RollPolicy

  fx/
    SpotQuote
    ForwardCurve
    Carry
    RateDifferential

  metals/
    SpotPrice
    LbmaFix
    RealYield
    EtfHolding
    CentralBankReserve

  macro/
    MacroSeries
    MacroRelease

  source/
    各资产的数据源适配器、解析、限流、备用源

  analysis/
    通用：收益、波动、回撤、趋势、相关性、风险
    专属：期限结构、carry、基差、库存、实际利率
```

边界：

```text
engine-market    标的、行情、参考数据、通用分析
engine-llm       模型客户端、传输、健康、用量、协议适配
engine-assess    投研编排、分析师、报告
local/cloud      存储、调度、entitlement、宿主回退
```

`engine-market` 仍然只依赖：

```text
engine-model / engine-config / engine-ports / freeway-commons
```

---

## 6. 存储设计

### 6.1 原则

- 新资产不复用 `cloud_bars(code, market, period, is_index...)` 作为主表；
- 旧股票表保留，股票路径不动；
- 新表按 `instrument_id` 组织；
- 所有表带 `as_of`、`source`、`ingest_id`；
- 期货曲线、库存、持仓不能塞进 K 线表；
- local SQLite 与 cloud PostgreSQL 结构语义一致，但实现各自维护。

### 6.2 Cloud PostgreSQL

建议新增：

```text
cloud_instrument
cloud_instrument_alias
cloud_trading_calendar
cloud_bar_series
cloud_bar
cloud_quote_snapshot
cloud_curve_point
cloud_macro_series
cloud_commodity_inventory
cloud_commodity_positioning
```

核心字段：

```text
instrument_id
asset_class
venue
symbol
contract
currency
unit
calendar_id
period
session
adjustment_type
roll_rule
d
open/high/low/close/settlement
volume/amount/open_interest
as_of
source
ingest_id
```

建议：

- `cloud_bar_series` 保存 `(instrument_id, period, adjustment_type, roll_rule,
  session, source, ingest_id)`，`cloud_bar` 通过 `series_id` 关联；
- 或将上述字段直接作为 `cloud_bar` 主键的一部分，先简单实现，后续再规范化；
- `instrument_id` 不替代 `StockIdentity`，股票仍可双写到旧 `cloud_bars`；
- dataset 命名建议：

```text
market.instrument
market.calendar
market.bar
market.curve
macro.series
commodity.inventory
commodity.positioning
metal.holding
```

### 6.3 Local SQLite

保持同样逻辑表，路径与现有账户/公开数据布局一致：

```text
quote.db      现有股票行情
instrument.db 新标的/日历/曲线/宏观
```

不要新建独立存储项目，也不要把新资产塞进股票 `quote.db` 的 `bars` 表。

### 6.4 迁移策略

1. 新增表，不改旧表；
2. 股票先写 `InstrumentId` 映射；
3. 旧股票路径继续读 `cloud_bars` / `quote.db`；
4. 新资产写新表；
5. 验证期双读；
6. 等新路径稳定后再决定是否合并旧表。

---

## 7. 数据源设计

### 7.1 数据源描述

每个源声明：

```text
assetClasses
venues
topics
delayed / realtime
license / entitlement
rate limit
```

### 7.2 各资产来源建议

| 资产 | 主要来源 | 备注 |
|---|---|---|
| 股票 | 现有东财/Tencent/新浪/巨潮 | 不动 |
| 商品期货 | 上期所/大商所/郑商所/INE/CFFEX，LME/COMEX/NYMEX | 合约主数据、结算价、库存、仓单 |
| 外汇 | OANDA/Refinitiv/Bloomberg/ECB/FRED | 24×5、无统一成交量、远期曲线 |
| 贵金属 | LBMA/COMEX/ETF 发行商/World Gold Council/FRED | 现货/期货、定盘价、实际利率 |
| 宏观 | FRED/世界银行/国家统计局/央行 | 发布日历、修订版本 |

### 7.3 数据质量

通用规则：

```text
非正价格
high < low
重复行
日期不在交易日历
结算价缺失
成交量/持仓异常
时区错位
```

资产专属：

```text
商品：合约到期后仍有行情、换月跳空、库存单位
FX：bid/ask 倒挂、24h 会话拼接、周末边界
贵金属：盎司/克单位、现货/期货混用
```

### 7.4 Entitlement

行情授权、交易所数据、FX 数据都可能需要账号/许可。  
`engine-market` 只定义 source descriptor；凭据和 entitlement 由宿主配置，不能写进代码。

---

## 8. 投研分析设计

### 8.1 两类分析

**通用量化分析**（所有资产）：

```text
收益率、波动率、最大回撤
趋势、动量、均值回归
技术指标
相关性、beta、风险分解
情景/压力测试
```

**资产专属研究**：

| 资产 | 核心维度 |
|---|---|
| 股票 | 财报、估值、行业、资金流 |
| 商品 | 期限结构、基差、库存、展期收益、持仓、季节性 |
| 外汇 | 利差、carry、PPP、国际收支、央行、隐含波动率 |
| 贵金属 | 实际利率、美元、ETF 持仓、央行储备、租赁利率 |

### 8.2 研究配置

```java
public interface AssetResearchProfile {
    AssetClass assetClass();
    List<Analyst> analysts();
    List<DataRequirement> requirements();
    ReportSchema reportSchema();
}
```

`engine-assess` 按 `AssetClass` 选择分析师集合，不能让股票财报分析师处理期货/FX。

### 8.3 点时与可复现

- 所有研究查询带 `asOf`；
- 宏观数据按发布日而不是报告期；
- 期货连续合约固定 roll 规则；
- 股票复权固定 factor 版本；
- 报告引用数据时必须带 source/as_of。

---

## 9. API / UI 设计

### 9.1 新接口

```text
GET /api/instruments?assetClass=FUTURE&q=黄金
GET /api/instruments/{instrumentId}/quote
GET /api/instruments/{instrumentId}/bars?period=1D&adjustment=ROLL
GET /api/instruments/{instrumentId}/curve
GET /api/instruments/{instrumentId}/research
```

`instrumentId` 使用 URL 编码后的 canonical 字符串：

```text
FUTURE%3ASHFE%3Aau%3A2612
```

### 9.2 兼容

- 旧股票接口继续工作；
- 前端逐步从 `code + market` 迁移到 `instrumentId`；
- 自选、预警、组合、诊断支持 `InstrumentId`；
- 展示层必须显示资产类别、币种、单位、合约月；
- 不能默认“代码=股票、价格=人民币”。

---

## 10. 与现有代码的兼容策略

### 10.1 不动的部分

```text
Market 枚举
StockIdentity / StockInfo
GlobalQuote
StockCatalogPort
FundamentalPort / SectorPort / ValuationSnapshotPort
cloud_bars / quote.db 现有股票行情
```

### 10.2 新增部分

```text
AssetClass / Venue / InstrumentId / Instrument
Bar / BarSpec / InstrumentQuote
InstrumentCatalogPort / PriceSeriesPort / InstrumentQuotePort
TradingCalendarPort / CurvePort / MacroSeriesPort
```

### 10.3 适配器

```text
StockIdentityAdapter → InstrumentId
EquityPriceSeriesAdapter → PriceSeriesPort
EquityQuoteAdapter → InstrumentQuotePort
```

股票路径继续使用旧端口；新资产只使用新端口。  
等新资产稳定后，再评估是否让股票内部也走新端口。

---

## 11. 分阶段实施

### 阶段 0：设计冻结（1～2 周）

> 细化规范、枚举、BarSpec 与表结构迁移方案见
> [global-asset-market-stage0.md](global-asset-market-stage0.md)。

产出：

```text
InstrumentId 规范
AssetClass / Venue 枚举
BarSpec / Adjustment / Roll 规则
存储 schema
API 契约
数据源清单
```

验收：

```text
设计评审通过
主键/规范字符串不再变化
股票兼容方案明确
```

### 阶段 1：Instrument 核心 + 股票兼容（3～4 周）

交付：

- `InstrumentId` / `Instrument` / `InstrumentAlias`；
- 股票 `StockIdentity` 映射；
- 通用 `Bar` / `InstrumentQuote` / `BarSpec`；
- `TradingCalendarPort`；
- 旧股票端口适配器；
- 不改变现有股票分析结果。

验收：

```text
股票行情、诊断、回测结果与改造前一致
新老标的查询可共存
```

### 阶段 2：商品期货试点（6～8 周）

范围：

```text
上期所/大商所/郑商所/INE 的主力合约
合约主数据
连续合约 + 固定 roll 规则
K 线 + 结算价 + 持仓量
期限结构 + 基差 + 库存
商品技术分析 + 期限结构分析
自选/预警支持商品合约
```

验收：

```text
能对一个商品品种输出完整投研报告
连续合约换月规则可追溯
库存/基差与行情口径一致
```

### 阶段 3：外汇 / 贵金属（各 4～6 周）

外汇：

```text
即期 / 远期
利差 / carry
24×5 日历
无成交量处理
```

贵金属：

```text
现货/期货
LBMA 定盘价
实际利率
ETF 持仓
央行储备
```

### 阶段 4：投研编排与跨资产（6～8 周）

```text
资产类别分析师
跨资产相关性 / 宏观传导
报告模板与诊断接入
Web/TUI 展示
```

### 总工期

从设计到“全球多资产可用”，合理预期 **6～9 个月**；  
数据授权、合约规则和质量校验通常比代码更耗时。

---

## 12. 验收标准

每个阶段都必须满足：

1. 原有股票路径全量测试通过；
2. 新资产有独立的标的、日历、行情、研究验收；
3. 所有数据带 `as_of`、`source`，可复现；
4. 期货连续合约规则版本化；
5. 不引入 `engine → local/cloud` 反向依赖；
6. 新资产不强行复用股票财报/行业/估值模型；
7. 文档、schema、API 契约同步更新。

---

## 13. 风险与开放问题

### 风险

- **数据授权**：交易所行情、FX、LBMA 可能有许可限制；
- **连续合约口径**：不同 vendor 的连续合约不可直接比较；
- **时区/会话**：FX 24×5、商品夜盘、假期差异；
- **单位/币种**：盎司/克/千克、美元/人民币；
- **历史修订**：宏观数据、库存、持仓会修订，必须保留版本；
- **兼容性**：自选/预警/组合/诊断都从 `code` 迁移到 `InstrumentId`；
- **过度设计**：不要第一版就接全球所有交易所。

### 开放问题

> 阶段 0 已对 `InstrumentId`、US venue、合约格式、连续合约、分区、local 库名、
> 股票双写和 history 作出决策，见
> [global-asset-market-stage0.md](global-asset-market-stage0.md) 第 7 节。
> 以下问题保留为后续阶段仍需确认的产品/数据范围问题。

1. 商品先覆盖国内四家交易所，还是同时接 LME/COMEX？
2. 连续合约默认 roll 规则由谁定义：产品固定还是用户可选？
3. FX 数据源选商业 vendor 还是免费源（ECB/FRED）起步？
4. 贵金属现货与期货是否共用 `AssetClass.METAL`，用什么字段区分？
5. 自选/预警/组合是否第一阶段就支持非股票标的？
6. 历史数据回溯范围：商品 5 年、FX 10 年、贵金属 20 年？

---

## 14. 非目标

本轮设计明确不做：

```text
不新建独立存储项目
不一次性接全球所有交易所
不做交易/下单/结算
不做逐笔撮合/托管行情
不把股票财报模型套到商品/FX/贵金属
不立即改动现有 cloud_bars / quote.db 股票表
```

---

## 15. 下一步

先完成阶段 0 的四项冻结：

```text
1. InstrumentId canonical 规范
2. AssetClass / Venue 枚举
3. BarSpec / Adjustment / Roll 规则
4. cloud/local 新表结构与迁移策略
```

这四项确定后再开始商品期货试点；否则先写数据源、后改标的模型，会反复返工。
