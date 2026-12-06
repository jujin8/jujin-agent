# 全球多资产市场：阶段 0 设计冻结

> 状态：设计冻结草案（2026-12-06）。
> 本轮只落文档，不改代码、不建表、不搬数据。
> 目标：把 `InstrumentId`、`AssetClass`/`Venue`、`BarSpec`、表结构与迁移方案定死，
> 作为后续阶段 1（Instrument 核心 + 股票兼容）和阶段 2（商品期货试点）的实施基线。

---

## 0. 冻结范围

本文件冻结以下四项：

1. `InstrumentId` 规范；
2. `AssetClass` / `Venue` 枚举；
3. `BarSpec` / `AdjustmentType` / `RollSpec` 规则；
4. Cloud PostgreSQL 与 Local SQLite 的表结构和迁移方案。

不在本文件冻结：

- 具体数据源和授权；
- 商品/FX/贵金属分析师集合；
- 前端交互；
- tick 级行情；
- 下单/交易链路。

---

## 1. InstrumentId 规范 v1

### 1.1 目标

`InstrumentId` 是所有新资产行情、曲线、研究、自选、预警、组合的稳定主键。

要求：

- 全局唯一；
- 不随显示名称、数据源、交易所代码变更；
- 可序列化为字符串；
- 可 URL 编码；
- 能表达股票、期货单合约、连续合约、FX、贵金属现货；
- 不强迫股票立即迁移。

### 1.2 类型

```java
public record InstrumentId(
    AssetClass assetClass,
    Venue venue,
    String symbol,
    String contract
) {
    public String canonical();
}
```

字段语义：

| 字段 | 含义 | 规则 |
|---|---|---|
| `assetClass` | 资产类别 | 见第 2 节 |
| `venue` | 交易/报价场所 | 见第 2 节 |
| `symbol` | 标的根代码 | 大写；交易所官方代码；不含合约月 |
| `contract` | 合约标识 | 期货为 `YYYYMM` 或 `CONT`；现货/股票/FX 为 null |

### 1.3 Canonical 字符串

格式：

```text
v1:{ASSET_CLASS}:{VENUE}:{SYMBOL}[:{CONTRACT}]
```

首版是否带 `v1:` 前缀需要固定；建议**内部主键带版本前缀**，展示和 URL 使用同一字符串。

示例：

```text
v1:EQUITY:SSE:600519
v1:EQUITY:SZSE:000001
v1:EQUITY:HKEX:00700
v1:EQUITY:US:AAPL
v1:FUTURE:SHFE:AU:202612
v1:FUTURE:SHFE:AU:CONT
v1:FX:OTC:EURUSD
v1:METAL:LBMA:XAUUSD
v1:METAL:OTC:XAGUSD
```

约束：

- 段分隔符只允许 `:`；
- 每段不得包含 `:`；
- `symbol`、`venue`、`contract` 统一大写；
- 中文期货品种使用交易所官方字母代码的大写形式（`AU`、`RB`、`CU`）；
- 股票代码保留交易所前导零（`00700`、`000001`）；
- `contract` 使用 `YYYYMM`，例如 `202612`；不使用两位年份，避免 2026/2126 歧义；
- 连续合约固定 `CONT`；
- `null` 或空字符串统一规范化为“无合约”；
- canonical 字符串一旦发布，不得改变语义；需要升级时使用 `v2:`。

### 1.4 校验规则

构造 `InstrumentId` 时必须校验：

```text
assetClass != null
venue != null
symbol 非空，长度 1..32，匹配 [A-Z0-9._-]+
contract 为空，或匹配 CONT，或匹配 \d{6}
assetClass == EQUITY 时 contract 必须为空
assetClass == FX 时 contract 必须为空
assetClass == METAL 且 kind == SPOT 时 contract 必须为空
assetClass == FUTURE 时 contract 必须为 YYYYMM 或 CONT
```

`InstrumentKind` 由 `Instrument` 提供，不放进 `InstrumentId`，避免主键膨胀。

### 1.5 股票映射

现有：

```java
StockIdentity(code, Market.CN/US/HK)
```

映射规则：

| 现有 | 新 InstrumentId |
|---|---|
| `CN` + 6 开头 | `v1:EQUITY:SSE:{code}` |
| `CN` + 0/3 开头 | `v1:EQUITY:SZSE:{code}` |
| `CN` + 4/8/9 开头 | `v1:EQUITY:BSE:{code}` |
| `HK` | `v1:EQUITY:HKEX:{code}`，保留前导零 |
| `US` | `v1:EQUITY:US:{ticker}` |

说明：

- 首版 US 使用 `Venue.US` 聚合值，因为现有 `StockIdentity` 没有交易所字段；
- 后续能拿到 NASDAQ/NYSE 精确 venue 时，通过 `InstrumentAlias` 增加别名，
  不修改旧 canonical；
- 不做自动 `CN` 前缀猜测之外的推断；无法确定 venue 时保留 `US`/`HK` 聚合值。

### 1.6 期货单合约与连续合约

单合约：

```text
v1:FUTURE:SHFE:AU:202612
```

连续合约：

```text
v1:FUTURE:SHFE:AU:CONT
```

规则：

- 同一品种同一 `Venue` 只允许一个 `CONT` 主键；
- 不同 roll 规则通过 `BarSpec.rollSpec` 区分，不创建多个 `CONT` 主键；
- 需要多个连续序列并存时，在 `BarSpec`/`cloud_bar_series` 层区分，不改变 instrument id；
- 单合约到期后 `Instrument.status = EXPIRED`，历史行情保留。

### 1.7 期权与价差预留

首版不实现，但规范预留：

```text
v1:FUTURE:SHFE:AU:202612?kind=OPTION&cp=C&strike=...
```

不建议在 `InstrumentId` 中塞 query 参数。  
期权/价差进入实施阶段时新增 `InstrumentKind.OPTION/SPREAD` 和独立 `contract` 编码规则，
仍以 `v1` 为前缀做扩展；若无法保持兼容，升 `v2`。

### 1.8 别名

```java
public record InstrumentAlias(
    String source,        // vendor / exchange / legacy
    String alias,         // 原始代码，如 "au2612"、"00700.HK"
    InstrumentId id,
    LocalDate validFrom,
    LocalDate validTo
) {}
```

要求：

- 别名只用于查询解析，不进入 canonical；
- 同一 alias 在不同 source 下可指向不同标的；
- 解析冲突必须报错，不能静默取第一个；
- 股票旧 `StockIdentity` 作为 `legacy` 别名继续可解析。

---

## 2. AssetClass / Venue 枚举

### 2.1 AssetClass

```java
public enum AssetClass {
    EQUITY,
    FUTURE,
    FX,
    METAL,
    RATES,   // 预留
    INDEX,   // 预留
    CRYPTO   // 预留
}
```

语义：

- `FUTURE`：交易所期货，包括商品、股指、国债、黄金期货；
- `METAL`：贵金属现货/基准价（XAUUSD、LBMA fix），黄金期货仍归 `FUTURE`；
- `FX`：即期/远期外汇；
- `EQUITY`：股票/ETF 等权益类；
- 后续若需要“商品现货”再增加 `COMMODITY_SPOT`，不要复用 `FUTURE`。

### 2.2 Venue

```java
public enum Venue {
    // 股票
    SSE, SZSE, BSE, HKEX, NASDAQ, NYSE, US,

    // 中国期货
    SHFE, DCE, CZCE, INE, CFFEX,

    // 海外期货/贵金属
    LME, COMEX, NYMEX, LBMA,

    // 场外/聚合
    OTC
}
```

说明：

- `US` 是首版美股聚合 venue，解决旧 `StockIdentity` 无交易所的问题；
- 能拿到精确交易所后，新标的用 `NASDAQ`/`NYSE`；
- `OTC` 用于 FX 和无法归入单一交易所的现货报价；
- 不在枚举中放国家，放交易场所。

### 2.3 InstrumentKind

```java
public enum InstrumentKind {
    SPOT,
    FUTURE,
    CONTINUOUS,
    FORWARD,
    INDEX,
    ETF,
    OPTION,
    SPREAD,
    PERP
}
```

首版实际使用：

```text
SPOT / FUTURE / CONTINUOUS / FORWARD / INDEX / ETF
```

### 2.4 InstrumentStatus

```java
public enum InstrumentStatus {
    ACTIVE,
    EXPIRED,
    DELISTED,
    PENDING
}
```

### 2.5 Currency / Unit

- `currency` 使用 ISO 4217 大写：`CNY`、`USD`、`HKD`、`EUR`、`JPY`。
- `unit` 使用稳定枚举/字符串：`SHARE`、`LOT`、`OUNCE`、`GRAM`、`KILOGRAM`、`BARREL`、`TON`。
- 价格单位必须与 `unit` 一起解释，不能只存数字。

---

## 3. BarSpec 规范

### 3.1 BarPeriod

现有 `KlinePeriod` 只有 `DAILY/WEEKLY/MONTHLY`，新资产需要更细粒度。  
新增 `BarPeriod`，不修改旧 `KlinePeriod`：

```java
public enum BarPeriod {
    MIN_1, MIN_5, MIN_15, MIN_30,
    HOUR_1, HOUR_4,
    DAY_1, WEEK_1, MONTH_1
}
```

映射：

```text
KlinePeriod.DAILY   -> BarPeriod.DAY_1
KlinePeriod.WEEKLY  -> BarPeriod.WEEK_1
KlinePeriod.MONTHLY -> BarPeriod.MONTH_1
```

首版商品可以先只支持 `DAY_1` 和 `MIN_5`；FX 支持 `MIN_1/HOUR_1/DAY_1`。

### 3.2 AdjustmentType

```java
public enum AdjustmentType {
    NONE,
    EQUITY_FACTOR,
    FUTURES_BACK,
    FUTURES_RATIO
}
```

| 类型 | 适用 | 说明 |
|---|---|---|
| `NONE` | FX、贵金属现货、原始期货 | 不复权 |
| `EQUITY_FACTOR` | 股票 | 使用现有复权因子 |
| `FUTURES_BACK` | 连续期货 | 换月后调整历史价格 |
| `FUTURES_RATIO` | 连续期货 | 比例复权，保留百分比收益 |

### 3.3 RollRule / RollSpec

```java
public enum RollRule {
    NONE,
    OPEN_INTEREST,
    VOLUME,
    FIXED_DAYS_BEFORE_EXPIRY,
    CALENDAR
}

public record RollSpec(
    RollRule rule,
    int daysBeforeExpiry,
    int minDaysBetweenRolls,
    String calendarId
) {}
```

规则：

- `NONE` 用于单合约/非连续；
- `OPEN_INTEREST`/`VOLUME` 按主力标准换月；
- `FIXED_DAYS_BEFORE_EXPIRY` 以最后交易日为基准；
- `CALENDAR` 使用显式换月日历；
- 连续合约必须提供非 `NONE` 的 `RollSpec`；
- 同一个 `CONT` 允许不同 `BarSpec` 产生不同序列，但必须能区分和追溯。

### 3.4 BarSpec

```java
public record BarSpec(
    BarPeriod period,
    AdjustmentType adjustmentType,
    RollSpec rollSpec,
    String session,
    PriceType priceType
) {
    public String seriesKey();
}
```

```java
public enum PriceType {
    CLOSE,
    SETTLEMENT
}
```

约束：

- `session` 为 `ALL`、`DAY`、`NIGHT` 或交易所定义的命名会话；
- 股票复权必须用 `EQUITY_FACTOR`；
- FX/贵金属现货必须用 `NONE`；
- 连续期货必须用 `FUTURES_BACK` 或 `FUTURES_RATIO`；
- `seriesKey()` 必须稳定，用于缓存键和 `cloud_bar_series` 唯一约束；
- `BarSpec` 变更属于口径变更，必须版本化并重算。

### 3.5 Bar 模型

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

对期货：

- `settlement` 必填或明确标注缺失；
- `openInterest` 尽量提供；
- `volume` 单位按 `Instrument.unit` 解释。

---

## 4. 表结构设计

### 4.1 设计原则

- 新表只服务新资产和股票兼容映射，不修改旧 `cloud_bars`；
- 主键使用 `instrument_id`，不再用 `market + code` 表达资产身份；
- 所有数据表带 `source`、`as_of`、`ingest_id`；
- 行情按日期分区；
- 合约元数据、日历、曲线、宏观、库存分表；
- local/cloud 语义一致，实现各自维护；
- 不新建独立存储项目。

### 4.2 Cloud PostgreSQL

建议 migration 顺序：

```text
V39__instrument_catalog.sql
V40__trading_calendar.sql
V41__bar_series_and_bars.sql
V42__curve_and_macro.sql
V43__commodity_and_metal_aux.sql
```

#### cloud_instrument

当前元数据：

```sql
CREATE TABLE cloud_instrument (
    instrument_id      text PRIMARY KEY,
    asset_class        varchar(16) NOT NULL,
    venue              varchar(16) NOT NULL,
    symbol             varchar(32) NOT NULL,
    contract           varchar(16),
    kind               varchar(16) NOT NULL,
    name               text NOT NULL,
    currency           char(3) NOT NULL,
    unit               varchar(16) NOT NULL,
    tick_size          double precision,
    lot_size           double precision,
    multiplier         double precision,
    first_trade_date   date,
    last_trade_date    date,
    settlement_type    varchar(32),
    calendar_id        text NOT NULL,
    status             varchar(16) NOT NULL,
    attributes         jsonb NOT NULL DEFAULT '{}'::jsonb,
    ingest_id          bigint NOT NULL,
    updated_at         timestamptz NOT NULL DEFAULT now()
);
```

索引：

```sql
CREATE INDEX idx_cloud_instrument_class_venue
    ON cloud_instrument (asset_class, venue, status);
CREATE INDEX idx_cloud_instrument_symbol
    ON cloud_instrument (symbol);
```

#### cloud_instrument_history

点时可复现的元数据修订：

```sql
CREATE TABLE cloud_instrument_history (
    instrument_id      text NOT NULL,
    valid_from         date NOT NULL,
    valid_to           date,
    asset_class        varchar(16) NOT NULL,
    venue              varchar(16) NOT NULL,
    symbol             varchar(32) NOT NULL,
    contract           varchar(16),
    kind               varchar(16) NOT NULL,
    name               text NOT NULL,
    currency           char(3) NOT NULL,
    unit               varchar(16) NOT NULL,
    tick_size          double precision,
    lot_size           double precision,
    multiplier         double precision,
    first_trade_date   date,
    last_trade_date    date,
    settlement_type    varchar(32),
    calendar_id        text NOT NULL,
    status             varchar(16) NOT NULL,
    attributes         jsonb NOT NULL DEFAULT '{}'::jsonb,
    source             text,
    ingest_id          bigint NOT NULL,
    PRIMARY KEY (instrument_id, valid_from)
);
```

> 阶段 1 只启用 `cloud_instrument`；`cloud_instrument_history` 建表但
> 不强制回填，阶段 2 商品合约启用 history 写入（见 7.8）。

#### cloud_instrument_alias

```sql
CREATE TABLE cloud_instrument_alias (
    source       text NOT NULL,
    alias        text NOT NULL,
    instrument_id text NOT NULL,
    valid_from   date NOT NULL DEFAULT '1970-01-01',
    valid_to     date,
    ingest_id    bigint NOT NULL,
    PRIMARY KEY (source, alias, valid_from)
);
CREATE INDEX idx_cloud_instrument_alias_id
    ON cloud_instrument_alias (instrument_id);
```

#### cloud_trading_calendar

```sql
CREATE TABLE cloud_trading_calendar (
    calendar_id  text NOT NULL,
    d            date NOT NULL,
    is_trading   boolean NOT NULL,
    sessions     jsonb NOT NULL DEFAULT '[]'::jsonb,
    source       text,
    ingest_id    bigint NOT NULL,
    PRIMARY KEY (calendar_id, d)
);
```

#### cloud_bar_series

```sql
CREATE TABLE cloud_bar_series (
    series_id        bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    instrument_id    text NOT NULL,
    period           varchar(16) NOT NULL,
    session          varchar(16) NOT NULL,
    adjustment_type  varchar(16) NOT NULL,
    roll_rule        varchar(24) NOT NULL,
    roll_params      jsonb NOT NULL DEFAULT '{}'::jsonb,
    price_type       varchar(16) NOT NULL,
    source           text,
    ingest_id        bigint NOT NULL,
    UNIQUE (instrument_id, period, session, adjustment_type,
            roll_rule, roll_params, price_type, ingest_id)
);
```

#### cloud_bar

按年分区：

```sql
CREATE TABLE cloud_bar (
    series_id      bigint NOT NULL,
    d              date NOT NULL,
    open           double precision NOT NULL,
    high           double precision NOT NULL,
    low            double precision NOT NULL,
    close          double precision NOT NULL,
    settlement     double precision,
    volume         bigint NOT NULL DEFAULT 0,
    amount         double precision NOT NULL DEFAULT 0,
    open_interest  bigint,
    source         text,
    as_of          timestamptz,
    ingest_id      bigint NOT NULL,
    PRIMARY KEY (series_id, d)
) PARTITION BY RANGE (d);
```

索引：

```sql
CREATE INDEX idx_cloud_bar_series_d
    ON cloud_bar (series_id, d DESC);
CREATE INDEX idx_cloud_bar_d_series
    ON cloud_bar (d, series_id);
```

分区管理复用现有 `CloudBarPartitionManager` 思路，但要改成按 `cloud_bar` 表名。

#### cloud_quote_snapshot

可选，首版可先不建；如果建：

```sql
CREATE TABLE cloud_quote_snapshot (
    instrument_id  text NOT NULL,
    as_of          timestamptz NOT NULL,
    bid            double precision,
    ask            double precision,
    last           double precision,
    volume         bigint,
    open_interest  bigint,
    source         text,
    ingest_id      bigint NOT NULL,
    PRIMARY KEY (instrument_id, as_of)
);
```

#### cloud_curve_point

```sql
CREATE TABLE cloud_curve_point (
    underlying_id  text NOT NULL,
    as_of          date NOT NULL,
    contract_id    text NOT NULL,
    tenor_days     integer,
    price          double precision NOT NULL,
    settlement     double precision,
    source         text,
    ingest_id      bigint NOT NULL,
    PRIMARY KEY (underlying_id, as_of, contract_id)
);
```

#### cloud_macro_series

```sql
CREATE TABLE cloud_macro_series (
    series_id      text NOT NULL,
    as_of          date NOT NULL,
    period         text NOT NULL,
    value          double precision,
    release_at     timestamptz,
    revised_at     timestamptz,
    source         text,
    ingest_id      bigint NOT NULL,
    PRIMARY KEY (series_id, as_of, period)
);
```

#### 商品/贵金属辅助表

```sql
cloud_commodity_inventory (
    instrument_id, as_of, warehouse, quantity, unit, source, ingest_id,
    PRIMARY KEY (instrument_id, as_of, warehouse)
)

cloud_commodity_positioning (
    instrument_id, as_of, category, long_qty, short_qty, source, ingest_id,
    PRIMARY KEY (instrument_id, as_of, category)
)

cloud_metal_holding (
    instrument_id, as_of, holder_type, quantity, unit, source, ingest_id,
    PRIMARY KEY (instrument_id, as_of, holder_type)
)
```

具体字段在阶段 2/3 再细化，本阶段只锁定“不塞进 bar 表”。

### 4.3 Dataset / ingest

新增 dataset：

```text
market.instrument
market.instrument_history
market.instrument_alias
market.calendar
market.bar_series
market.bar
market.curve
macro.series
commodity.inventory
commodity.positioning
metal.holding
```

规则：

- ingestion 复用 `cloud_data_ingest` / `cloud_data_version`；
- 每个 dataset 独立 active ingest；
- `cloud_bar_series` 的 `ingest_id` 与 `cloud_bar` 对齐；
- 换 roll 规则/复权口径必须产生新的 `series_id`，不能原地改历史；
- 旧 `quote.bars` 数据版本不变。

### 4.4 Local SQLite

新增一个公开数据库，建议：

```text
instrument.db
```

不要塞进现有 `quote.db` 的 `bars` 表，也不新建独立存储项目。

表与 cloud 语义一致：

```text
instrument
instrument_history
instrument_alias
trading_calendar
bar_series
bar
quote_snapshot
curve_point
macro_series
commodity_inventory
commodity_positioning
metal_holding
```

本地迁移：

- 复用 `PublicDatabases` / `_migrations_public`；
- 迁移文件放 `local-storage` 的 schema 目录；
- 测试使用临时 `JJ_HOME/JJ_DATA`；
- 不修改 `quote.db` 现有表；
- `instrument.db` 与 cloud 同一 logical schema，字段名保持一致。

### 4.5 迁移方案

#### 阶段 A：建表（无数据变更）

1. 新增 cloud V39–V43；
2. 新增 local `instrument.db` migration；
3. 旧表不删、不改、不双写；
4. 全量 verify 与 fresh DB / existing DB 启动测试。

#### 阶段 B：股票映射回填

1. 扫描现有 `cloud_bars` 的 distinct `(code, market)` 与本地股票目录；
2. 生成 `EQUITY` 的 `InstrumentId`；
3. 写 `cloud_instrument` / `cloud_instrument_alias`；
4. 生成 `calendar` 与股票 `bar_series` 映射；
5. **不双写股票行情**；阶段 1 的股票行情继续以旧表为唯一真源；
6. 回填幂等，重复执行不产生重复行。

#### 阶段 C：元数据与映射校验

- 校验 `InstrumentId` 映射覆盖全部股票；
- 校验 US/HK 代码、前导零、别名；
- 用测试夹具校验 `BarSpec.seriesKey()`、分区键和 `cloud_bar_series` 唯一约束；
- 阶段 1 不做生产行情双读；行情双读放到阶段 2 商品 shadow 验证。

#### 阶段 D：新资产接入

- 商品期货先写新表；
- 旧股票继续读写旧表；
- 新资产只读新表；
- 不强制一次性迁移所有股票。

#### 回滚

- 阶段 A/B 只新增表，回滚只需停止新路径；
- 旧表始终保留；
- 新表可通过 feature flag 关闭读取；
- 不做 destructive migration；
- 不在本阶段删除任何旧数据。

---

## 5. API 契约草案（阶段 0 只冻结语义）

```text
GET /api/instruments?assetClass=FUTURE&q=AU
GET /api/instruments/{instrumentId}
GET /api/instruments/{instrumentId}/quote
GET /api/instruments/{instrumentId}/bars
    ?period=DAY_1
    &adjustment=FUTURES_BACK
    &roll=OPEN_INTEREST
    &session=ALL
GET /api/instruments/{instrumentId}/curve
```

约束：

- `instrumentId` 使用 canonical 字符串 URL 编码；
- `bars` 的 `BarSpec` 必须显式，不能依赖默认复权；
- 返回体包含 `instrumentId`、`currency`、`unit`、`asOf`、`source`；
- 旧股票接口保留，不强制迁移。

---

## 6. 验收清单

阶段 0 完成必须通过：

- [ ] `InstrumentId` canonical 字符串可往返解析；
- [ ] 非法字符、空 symbol、错误合约格式均被拒绝；
- [ ] 股票映射覆盖 CN/US/HK 全量目录；
- [ ] 期货单合约与连续合约示例可区分；
- [ ] `BarSpec.seriesKey()` 稳定且唯一表达口径；
- [ ] `FUTURES_BACK` 与 `FUTURES_RATIO` 不会混用；
- [ ] cloud V39–V43 可在 fresh DB 和 existing DB 上升级；
- [ ] local `instrument.db` migration 可在临时数据根创建；
- [ ] 旧 `cloud_bars` / `quote.db` 不被修改；
- [ ] 回填 CLI 幂等，重复执行不重复插入；
- [ ] 元数据/映射校验通过；
- [ ] 阶段 1 不双写股票行情，旧表仍是唯一真源；
- [ ] 回滚开关可关闭新路径。

---

## 7. 决策记录（2026-12-06）

以下为阶段 0 的建议结论，作为阶段 1 的实施基线。

### 7.1 US 股票：固定 `Venue.US`

**结论**：首版所有美股使用 `v1:EQUITY:US:{ticker}`，不要求数据源先提供 NASDAQ/NYSE。

理由：

- 现有 `StockIdentity` 只有 `Market.US`，没有交易所字段；
- 强制要求精确 venue 会让股票目录迁移和数据源改造互相阻塞；
- 精确交易所放入 `Instrument.attributes.exchange`，作为展示/研究属性；
- 需要精确 venue 时通过 `InstrumentAlias` 增加别名，不改变 canonical 主键；
- 后续若必须拆成 `NASDAQ`/`NYSE` 主键，升 `v2`，不在 v1 内改变语义。

影响：美股 canonical 稳定，但 `Venue.US` 不是最终交易所维度；商品/FX 不受影响。

### 7.2 期货合约：固定 `YYYYMM`

**结论**：canonical `contract` 固定为 `YYYYMM`，交易所原生 `2612` 只作为 alias。

示例：

```text
canonical: v1:FUTURE:SHFE:AU:202612
vendor alias: au2612 / AU2612
```

理由：

- 两位年份在跨世纪/跨数据源时存在歧义；
- 各交易所/供应商的合约写法不一致，canonical 必须统一；
- alias 表可以保留交易所原生格式，方便源适配；
- 连续合约固定 `CONT`，不参与 `YYYYMM` 规则。

影响：所有合约解析器需要把 `2612` 规范化为 `202612`；存储主键统一。

### 7.3 连续合约：一个 `CONT`，规则放 `BarSpec`

**结论**：同一 `(AssetClass, Venue, Symbol)` 只允许一个 `CONT` 主键，所有换月规则由 `BarSpec.rollSpec` 表达。

理由：

- `InstrumentId` 表达“哪个连续标的”，不表达“用哪种换月规则”；
- 同一个连续标的可以同时存在主力/次主力/固定日期等不同序列；
- `cloud_bar_series` 用 `BarSpec` 区分序列，避免主键爆炸；
- 便于研究结果引用统一的 `instrument_id`，并在 `BarSpec` 中说明口径。

影响：`CONT` 不能直接返回“默认行情”；读取必须带 `BarSpec`。

### 7.4 期权/价差：延后到商品试点之后

**结论**：阶段 1、阶段 2 不实现期权和价差；保留 `InstrumentKind.OPTION/SPREAD` 枚举，但不产生正式 ID。

理由：

- 期权需要行权价、看涨/看跌、到期日、Greeks、隐含波动率曲面；
- 价差需要多腿组合、腿比例、保证金和结算规则；
- 这些会把阶段 1 的 Instrument 模型拉宽，影响商品期货 MVP；
- 商品期货试点只需要单合约和连续合约。

影响：首版 `InstrumentId` 不解析期权/价差；后续按第 1.7 节扩展或升 `v2`。

### 7.5 `cloud_bar`：首版就按年分区

**结论**：`cloud_bar` 从 V41 起按 `d` 年分区，不做“先不分区、以后再迁”。

理由：

- 商品/FX/贵金属历史数据量会快速超过单表舒适区；
- 现有 `cloud_bars` 已经是按年分区，复用 `CloudBarPartitionManager` 成本低；
- 分区表对按日期回填、归档、删除旧数据更友好；
- 后补分区需要重建表/搬数据，风险和工期都更高。

影响：V41 初始化时创建当年分区，回填时按年补分区；分区管理逻辑改为可配置表名。

### 7.6 Local 新库：使用 `instrument.db`

**结论**：本地新公开库命名为 `instrument.db`，不使用 `market.db`。

理由：

- `market` 范围过宽，未来包含行情、宏观、商品、FX 时容易变成第二个大杂烩；
- `instrument` 明确表达“标的/日历/序列/曲线”这一层；
- 与 cloud 的 `cloud_instrument*` 命名一致；
- 现有 `quote.db`、`reference.db`、`factor.db` 继续保留，不合并。

影响：`StoragePaths` 后续新增 `DB_INSTRUMENT`；local/cloud 逻辑表名保持一致。

### 7.7 股票阶段 1：不双写新 `cloud_bar`

**结论**：阶段 1 只回填股票 `InstrumentId`、日历和 `bar_series` 映射，不把股票行情双写到新 `cloud_bar`。旧 `cloud_bars` / `quote.db` 仍是股票行情唯一真源。

理由：

- 双写会引入两套行情一致性和回滚问题；
- 阶段 1 的目标是验证标的/日历/序列模型，不是迁移全部股票行情；
- 商品期货先写新表，可以在阶段 2 验证新行情链路；
- 等新链路稳定后，再决定是否把股票行情迁到新表，避免一次性大迁移。

影响：

- 阶段 1 不做生产双写；
- 可以写少量测试夹具做 schema/映射校验；
- 阶段 2 商品行情走新表，股票继续走旧表；
- 未来若迁移股票行情，另立阶段，带双读/回滚方案。

### 7.8 `cloud_instrument_history`：建表但不强制回填

**结论**：V39 同时创建 `cloud_instrument` 和 `cloud_instrument_history`；阶段 1 只写 current 表，不强制回填历史。阶段 2 商品合约启用 history 写入。

理由：

- 股票元数据变化少，阶段 1 不需要完整历史修订；
- 商品合约的挂牌、到期、规则修订需要点时可复现，阶段 2 必须启用；
- 先建表可以避免阶段 2 再做一次 schema migration；
- 不强制回填可以降低阶段 1 的数据迁移风险。

影响：

- 阶段 1 验收只要求 current 表正确；
- 阶段 2 商品合约必须写 history；
- 股票历史修订在需要时再补，不阻塞阶段 1。

---

## 8. 与现有代码的落点

新增模型建议放：

```text
engine-model:
  com.jujin.agent.market.model.AssetClass
  com.jujin.agent.market.model.Venue
  com.jujin.agent.market.model.InstrumentId
  com.jujin.agent.market.model.Instrument
  com.jujin.agent.market.model.Bar
  com.jujin.agent.market.model.BarSpec
```

新增端口建议放：

```text
engine-ports:
  InstrumentCatalogPort
  PriceSeriesPort
  InstrumentQuotePort
  TradingCalendarPort
  CurvePort
  MacroSeriesPort
```

实现放：

```text
engine-market:
  instrument/   目录、日历、映射
  series/       行情适配
  commodity/    期限结构、库存
  fx/           即期/远期
  metals/       现货/持仓
  source/       数据源
```

宿主：

```text
local/cloud:
  各自实现 instrument/bar/curve 等存储端口
  调度、回填、active ingest、entitlement
```

旧股票模型：

```text
Market / StockIdentity / StockInfo / GlobalQuote / cloud_bars / quote.db
保持不动，通过适配器接入新模型。
```

---

## 9. 下一步

阶段 0 评审通过后，进入阶段 1：

1. 实现 `InstrumentId` / `AssetClass` / `Venue` / `Instrument` / `BarSpec`；
2. 实现股票映射适配器；
3. 建 cloud/local 新表；
4. 回填股票元数据；
5. 双读校验；
6. 不改变现有股票分析结果。

阶段 1 验收通过后再开始商品期货数据源。
