# 数据规格

> jujin-agent v0.0.13 | 定义从数据采集 → 持久化 → 分析消费的完整契约

---

## 一、数据域总览

本项目覆盖七大数据域，通过 `DataCategory` 枚举标识：

| 数据域 | Category | 示例数据 | 主要来源 |
|--------|----------|---------|---------|
| 行情 | `MARKET` | 实时报价、K线、技术指标 | Tencent, Sina, Yahoo |
| 基本面 | `FUNDAMENTALS` | 财报、估值指标、分析师预期 | East Money, Infoway |
| 新闻 | `NEWS` | 财经新闻、快讯 | Cailian Press, East Money, Yahoo |
| 情绪 | `SENTIMENT` | 社区讨论、市场温度 | Guba, Infoway |
| 资金 | `FLOW` | 资金流向、龙虎榜 | East Money |
| 政策 | `POLICY` | 上市公司公告、监管政策 | 巨潮资讯 Cninfo |
| 环境 | `CONTEXT` | 行业排名、概念板块、强势股 | East Money, 同花顺 Fuyao, Infoway |

---

## 二、数据源注册表

每个 `SourceAdapter` 贡献一个或多个 `DataTopic`，按 contribution 顺序决定回退优先级。

### 2.1 行情 (QUOTE)

| # | Adapter | 市场 | Cred | 回退位置 |
|---|---------|------|------|---------|
| 1 | tencent-quote | CN/US/HK | 9 | 主数据源 |
| 2 | sina-quote | US | 7 | US fallback |

### 2.2 K线 (KLINE / WEEKLY_KLINE / MONTHLY_KLINE)

| # | Adapter | 周期 | 市场 | Cred | 策略 |
|---|---------|------|------|------|------|
| 1 | db-kline | DAILY | CN | 8 | 本地存储优先 |
| 2 | tickflow-kline | DAILY | CN | 8 | 分笔聚合，增量 |
| 3 | tencent-fq-kline | DAILY/WEEKLY/MONTHLY | CN | 9 | CN 主源（前复权） |
| 4 | sina-kline | DAILY/WEEKLY/MONTHLY | US | 6 | US主源 |
| 5 | yahoo-kline | DAILY | HK | 6 | HK主源 |

### 2.3 新闻 (NEWS)

| # | Adapter | 市场 | Cred | 特点 |
|---|---------|------|------|------|
| 1 | cailian-news | CN | 9 | 最快快讯 |
| 2 | news-cache | CN/US/HK | 8 | 本地回放 |
| 3 | eastmoney-news | CN/US/HK | 6 | 覆盖面广 |

### 2.4 情绪 (SENTIMENT)

| # | Adapter | 市场 | Cred | 特点 |
|---|---------|------|------|------|
| 1 | guba-sentiment | CN | 3 | 散户情绪（反向指标） |

> `xueqiu-sentiment` 已移除（雪球公开 API 永久关闭）。

### 2.5 基本面 (FINANCIALS)

| # | Adapter | 市场 | Cred | 特点 |
|---|---------|------|------|------|
| 1 | eastmoney-fundamentals | CN/US/HK | 8 | 主源，多市场 |
| 2 | fundamentals-cache | CN/US/HK | 8 | 本地回放 |
| 3 | infoway-fundamentals | CN/US/HK | 7 | 备用，需 API Key |

### 2.6 资金流 (FUND_FLOW)

| # | Adapter | 市场 | Cred | 特点 |
|---|---------|------|------|------|
| 1 | eastmoney-fundflow | CN | 7 | 主源 |
| 2 | volume-price-fundflow | CN | 5 | 量价关系推算（兜底） |

### 2.7 信号/板块 (SIGNALS / LIMIT_UP / HOT_STOCKS)

| # | Adapter | 市场 | Cred | 子数据 |
|---|---------|------|------|--------|
| 1 | eastmoney-signals | CN | 6-7 | 龙虎榜/一致预期/概念板块 |
| 2 | fuyao-sectors | CN | 5 | 同花顺概念板块 |
| 3 | daban-adapter | CN | 6 | 涨停强度/炸板率/连板高度 |

### 2.8 行业 (INDUSTRY)

| # | Adapter | 市场 | Cred | 特点 |
|---|---------|------|------|------|
| 1 | eastmoney-signals | CN | 6 | 申万行业排名 |
| 2 | infoway-market-sentiment | CN/US/HK | 7 | 市场温度+行业龙头 |
| 3 | fuyao-sectors | CN | 5 | 同花顺行业 |

### 2.9 政策/公告 (POLICY)

| # | Adapter | 市场 | Cred | 特点 |
|---|---------|------|------|------|
| 1 | cninfo-announcement | CN | 9 | 证监会指定披露平台 |

### 2.10 运行时数据源台账（`data_sources` 工具）

上面的注册表是**文档快照**；运行时以代码为准 —— 每个适配器的 `descriptor()` 返回
`SourceDescriptor`，`DataFeed.sources()` 把静态描述与健康度快照合并成 `SourceInfo`。
`data_sources` 工具直接读这份台账，**只读、绝不触发任何上游请求**
（不调用 `DataFeed.healthCheck()`，那个会真实 fetch）。

| 字段 | 含义 |
|---|---|
| `id` | 适配器名（`SourceAdapter.name()`），也是 `skipAdapters` 等接口使用的键 |
| `provider` | 数据提供方标识；默认等于 `id` |
| `mode` | `LIVE` 外部实时 / `LOCAL_CACHE` 本地缓存 / `DERIVED` 本地派生 |
| `asOf` | 历史取材方式：`ADAPTER` / `STORAGE` / `NONE`（见下） |
| `costTier` | 成本档位：`FREE` / `FREE_TIER` / `PAID`（路由排序用，不代表实际计费） |
| `writeBackMarkets` | 该源会**真正写入 KlineStore** 的市场（空集=不写库）；刷新只认声明了目标市场的源 |
| `topics` / `markets` | 覆盖的数据主题与市场 |
| `registrationOrder` | 注册顺序，从 0 开始；数字越小越优先 |
| `available` | 配置/凭证是否可用（`SourceAdapter.isEnabled()`），与失败熔断无关 |
| `circuitOpen` | 连续失败触发的熔断是否打开 |
| `routingEnabled` | 实际会不会被路由尝试 = `available && !circuitOpen` |
| `consecutiveFailures` | 当前连续失败次数（成功即清零） |
| `successCount` / `failureCount` | 进程内累计成功 / 失败次数 |
| `lastSuccess` / `lastFailure` | 最近一次成功 / 失败时间 |
| `lastError` | 最近一次失败的原始错误（供诊断；工具输出只给 `briefError`） |
| `lastLatencyMs` | 最近一次 adapter 调用的耗时（毫秒） |
| `authEnv` | 需要的认证**环境变量名**（只有名字，绝不含值）；无需认证为空 |
| `notes` | 一句话说明（持久化能力、兜底关系等） |

> **字段名 vs 工具标签**：`registrationOrder` 数据字段从 **0** 起，工具显示为 `[01]`
> （= order+1，方便人读）；`routingEnabled` 显示为 `routing`；`successCount` /
> `failureCount` 显示为 `success` / `failure`；`lastError` 显示为脱敏后的 `briefError`；
> `asOf` 显示为 `NONE` / `ADAPTER` / `STORAGE`。

**工具用法**：`data_sources` 可选 `topic`（如 `QUOTE`）与 `market`（`CN` / `US` / `HK`）
过滤；非法值会 `FAILED` 并列出允许值；过滤后为空返回 `OK` + “没有匹配的数据源”
（空结果不是失败）。判断“有哪些源 / 为什么没数据 / 数据从哪来 / 要不要刷新”时先看它，
**不要逐个源去试 fetch**。

**`registrationOrder` 与取数模式**：

- `FIRST_HIT`：按候选顺序串行尝试，失败（异常）就换下一个，返回首个非空结果。
  注册顺序就是默认优先级，调整注册顺序等于调整线上取数策略。
- `MERGE`：并行调用所有 `routingEnabled`（可用且未熔断）且匹配的源，顺序不影响最终结果；
  多条数据的采信由 `DataItem.credibility()` 决定（见第五节合并策略）。

**路由策略 `RouteProfile`**（当前用于 quote 刷新：`refresh_data` 的 `profile` 参数 / 后续端点）：

| profile | 行为 | 排序 |
|---|---|---|
| `quality`（默认） | MERGE：并行全部可用源，按 credibility 合并。**不代表"数据一定更好"**，只是多源合并不漏数据 | 注册顺序 |
| `speed` | FIRST_HIT：首个非空即返回 | 最近一次实测 `lastLatencyMs` 升序；未知延迟排后；再按注册顺序 |
| `cost` | FIRST_HIT | `costTier`（FREE &lt; FREE_TIER &lt; PAID）→ 本地缓存/派生/实时 → 注册顺序 |
| `local_first` | FIRST_HIT | 本地缓存/派生/实时 → `costTier` → 注册顺序（quote 刷新时本地缓存已排除，实际在网络源间排序） |

不可用（`available=false`）与熔断（`circuitOpen=true`）的源在任何 profile 下都不参与路由。
`descriptor()` 抛异常时按 LIVE/FREE 兜底排序，不会让路由崩溃。

**行情标准（全仓唯一）**：价格存**不复权真实价**（读取时按 `adj_factor` 前复权）；
成交量统一为**手**；成交额统一为**万元**。所有写库路径走
`MarketBarIngestor` → `BarNormalizer`（按 `SourceDescriptor` 声明的 PriceAdjustment/
VolumeUnit/AmountUnit/Currency 归一化，非 RAW/未声明/非法 OHLC/重复日期都会被拒绝或去重）。
**本版 K 线写库只承诺 CN**：`tickflow-kline` 只写 CN（不再写 US/HK），`sina-kline`/`yahoo-kline`
US/HK 写库暂停（读取保留）；HK/US 以后统一扩。CN 主源由台账策略决定（默认 `tencent-fq-kline`）。
回填深拉、指数采集、周/月派生的写库同样只走 ingestor（指数走 `upsertIndex`，
派生数据已是 手/万元、不会再除一次）。成交额迁移（V101）只执行一次，并在**同一事务**里
写入自证标记 `quote.db.app_meta.amount_unit=wan`（数据 ÷10000、账本记录 V101、标记三者原子）。
启动时校验：`bars` 非空必须有该标记，且抽样核对 `amt/(volume×price)` 量级（万元应≈0.01，
旧元口径≈100，成交量误用股≈0.0001，按 90% 样本判定）—— 标记缺失或量级不符**直接启动失败**，
不会带着错口径继续写库。迁移后 factor.db 的 `caliber:factors` 被标记过期 ——
下一次**全量**预计算会清库并从最早历史重算，增量预计算会被拒绝直到全量完成；
每日采集末尾的 `sync()` 检测到口径过期会直接转全量（已有任务在跑时只报“进行中”，不重复启动）。

**quote 刷新只认“真正落库”的源**：`refresh_data(kind=quote)` 的 MERGE / FIRST_HIT
都会排除本地缓存 `db-kline` **以及所有未在 `writeBackMarkets` 声明目标市场的源** ——
只看返回内容会把“没写库”的源算成刷新成功（实测 0.001s 返回 1 根）。
例如本地缓存 `db-kline` 与未声明写库市场的只读源都不参与；
`tencent-fq-kline` / `tickflow-kline` 都声明写 CN，才是 CN 刷新源。因此 `speed` / `cost` / `local_first`
只在**真正写库的网络源之间**排序（`local_first` 在逐出本地缓存后自然退化为网络源排序）；
`quality` 也不是“保证更新”，网络源全失败时返回空结果/0 根，**不会**回落到本地旧数据。
排除只作用于这条刷新路径，普通采集、回填、诊断仍可使用本地缓存。

**手工指定 `source`（强制单源）**：`refresh_data(kind=quote, source="tencent-fq-kline")`
只走该网络源。仅允许 `available=true`、`circuitOpen=false`、`mode=LIVE` 且覆盖
`KLINE_DAILY` 的源（全市场还须覆盖 CN；按 codes 须覆盖每个代码的市场）；
本地缓存/派生源会被拒绝并提示用 `data_sources` 查看可用网络源；目标市场还必须在该源的
`writeBackMarkets` 中。本版行情刷新**只接受 CN**（非 CN codes 直接 FAILED，HK/US 读取可用但写库暂停）。
CN 刷新只认真正写 CN KlineStore 的 LIVE 源（默认腾讯主源；TickFlow 按 source 显式或主源失败时使用）。
失败/0 根直接 `FAILED`，**不回落**其他源；与 `profile` 同时传时 source 优先（非法 profile
会被忽略而不是报错），输出会写明 `source=...` 与“profile 未参与”。source id 来自
`data_sources`（只读台账）。全市场 `max_age_days>0` 且全部新鲜时仍是 OK no-op，不是 FAILED。

**`max_age_days` 全新鲜不是失败**：全市场增量刷新时，若所有标的都足够新（`skipped>0`、
没有需要刷新的），工具返回 `OK` + “全部已是最新（跳过 K 只）”；只有真的尝试过且网络源
没有数据（`skipped=0`、`total>0`、`bars=0`）才返回 `FAILED`。部分成功返回 `PARTIAL`
并给出“写入 N 根 / 成功 S 只 / 失败 M 只 / 跳过 K 只”。

**HTTP 端点**：`GET /api/data/sources?topic=QUOTE&market=CN` 返回
`{profiles:[...], sources:[...]}`（按注册顺序的扁平数组，字段同上表，另含脱敏后的
`briefError`）。只读快照，不调 `healthCheck()`、不触发任何 adapter；过滤为空 200 + 空数组，
非法 topic/market 400。

**`mode` 决定“缺数据”该往哪查**：`LIVE` 先查网络/上游限流；`LOCAL_CACHE` 查本地库
（例如 `db-kline`，数据在 `KlineStore`）；`DERIVED` 查它的上游输入（例如
`volume-price-fundflow` 依赖本地 K 线，没有 K 线就没有资金流）。

**`asOf` 的三种语义**（不要混为一谈）：

- `ADAPTER`：适配器自己按日期取数（如 `daban-adapter`）。**日期参数已接入，但实际回放
  覆盖取决于上游、尚未验证到位**；asOf 回放不写 `LimitUpCache`，避免上游失败时落一份
  `ztCount=0` 且日后不补正的假快照。
- `STORAGE`：数据可用于历史回放，但由本地存储 / `TopicDataResolver` 按 asOf 读取；
  适配器的 `fetch(asOfDate)` 仍 fail-closed 返回空（如 `tencent-fq-kline`、`db-kline`、
  `sina-kline`、`yahoo-kline`、`tickflow-kline`），避免把“今天的数据”泄漏进历史区间
  （前视偏差）。
- `NONE`：不支持历史回放（默认）。

**健康度语义**：`available=false`（例如 Infoway 未配置 `INFOWAY_API_KEY`）的源
**完全不参与路由**：`collectAll` 不会把它列入候选，`fetchFirstHit` 直接跳过，
因此也不会产生成功/失败记录。连续失败 3 次打开 `circuitOpen`；每 5 分钟只是把
`disabled` 清掉，**下一次真实业务调用才是恢复探测**（`healthCheck()` 本身不写台账统计，
不会让熔断源因为被探测而看起来“恢复”）。`successCount` / `failureCount` 是累计值，
不受熔断状态影响。`MERGE` 中适配器正常返回空、`FIRST_HIT` 中“正常返回但没命中”的调用
都只更新 `lastLatencyMs`，既不算成功也不重置连续失败计数。

**`briefError`**：工具输出里的错误摘要，单行（换行/制表符压成空格）、最多 160 字符；
会脱敏 `Authorization: Bearer …`、JSON 键值（`"apiKey":"…"` / `"token":"…"`）、
URL userinfo（`https://user:pass@host` → `https://***@host`）以及
`apiKey=` / `key=` / `token=` / `password=` / `sig=` 等查询参数。`lastError` 原始值
只留在 `SourceInfo` / `adapterHealth()` 里供诊断。

> **`GET /api/datafeed` 的 `enabled` 是 legacy 字段**：仍等于 `!circuitOpen`
> （只表示"没被失败熔断"），与台账的 `available`（凭证/配置可用）不是一回事；
> 新代码请用 `available` + `circuitOpen` + `routingEnabled`。

---

## 三、数据主题 → 分析师映射

每个分析师通过 `dataSpecs()` 声明数据需求，`TopicDataResolver` 按需供应：

| 分析师 | Role | 消费的 Topic | 新鲜度 | 必需？ | 备注 |
|--------|------|-------------|--------|-------|------|
| AnalystMarket | 技术 | — (不通过 DataFeed) | — | 是 | 直接使用预计算的 TechnicalSummary/WeeklySummary/RiskMetrics，不声明 dataSpecs |
| AnalystFundamentals | 基本面 | FINANCIALS, INDUSTRY | FUNDAMENTAL, NEWS_CYCLE | 是 | |
| AnalystSentiment | 情绪 | NEWS, SENTIMENT | DAILY | 否 | |
| AnalystNews | 新闻 | NEWS | NEWS_CYCLE | 否 | |
| AnalystPolicy | 政策 | NEWS, INDUSTRY | NEWS_CYCLE | 否 | |
| AnalystLockup | 解禁 | NEWS, POLICY | NEWS_CYCLE | 否 | |
| AnalystHotMoney | 游资 | FUND_FLOW, NEWS, SIGNALS | INTRADAY, DAILY, DAILY | 否 | SIGNALS=龙虎榜/一致预期，非社区情绪 |

---

## 四、新鲜度阈值

统一调优点，定义在 `TopicDataResolver.AGE_LIMITS`：

| Freshness | 时限 | 适用场景 |
|-----------|------|---------|
| `REALTIME` | ≥30秒 | QUOTE |
| `INTRADAY` | ≥1小时 | FUND_FLOW |
| `DAILY` | ≥1天 | KLINE |
| `NEWS_CYCLE` | ≥7天 | NEWS, SIGNALS, POLICY |
| `FUNDAMENTAL` | ≥30天 | FINANCIALS, CONSENSUS |
| `STABLE` | ≥90天 | WEEKLY_KLINE, MONTHLY_KLINE |

---

## 五、合并策略 (TopicNormalizer)

| Topic | 策略 | 行为 |
|-------|------|------|
| QUOTE | `mergeFirst` | 取credibility最高的有数据源 |
| KLINE/WEEKLY/MONTHLY | `mergeKline` | 按日期去重，高cred覆盖低cred |
| NEWS | `normalizeNews` | 全量合并，按标题去重（LinkedHashMap 保序） |
| SENTIMENT | `mergeText` | 合并所有文本，去重行 |
| FINANCIALS, FUND_FLOW, SIGNALS | `mergeFirst` | 取credibility最高 |
| INDUSTRY | `mergeFirst` | 取credibility最高 |
| POLICY | `mergeFirst` | 取credibility最高 |

---

## 六、持久化策略

### 6.1 持久化矩阵

| 数据 | 持久化 | 格式 | 位置 | 回测快照 |
|------|--------|------|------|---------|
| K线日/周/月 | ✅ | binary 56B/rec | `kline/{MKT}/{code}.bin` | ✅ 天然时序 |
| 新闻 | ✅ | JSONL | `news/{code}.jsonl` | ✅ date-filtered |
| 基本面 | ✅ | SQLite | `<JJ_DATA>/reference.db` (fin_data 表；原 fundamental.db 已合并) | ✅ date-filtered |
| 资金流 | ✅ | JSONL | `fundflow/{code}.jsonl` | ✅ date-filtered |
| 分析师预期 | ✅ | JSONL | `consensus/{code}.jsonl` | ✅ date-filtered |
| 公告 | ✅ | JSONL | `announcements/{code}.jsonl` | ✅ date-filtered |
| 预计算因子/技术指标 | ✅ | SQLite | `<JJ_DATA>/factor.db`（活动，含 v2 表）+ `<JJ_DATA>/factor-archive/factor-YYYY.db`（按年只读分区） | ✅ asOf 切片 |
| 市场日快照 | ✅ | SQLite | `<JJ_DATA>/quote.db` (daily_chunk / market_context，回测热路径主源) | ✅ asOf 切片 |
| 板块时序 | ✅ | JSONL | `sectors/{source}_{type}.jsonl` | ❌ 全局时序 |
| 概念板块(按股) | ❌ 直播 | — | — | — |
| 市场温度 | ❌ 直播 | — | — | — |
| 龙虎榜 | ❌ 直播 | — | — | — |

### 6.2 JSONL 行格式

```yaml
news/{code}.jsonl:
  {"date":"2026-07-05","title":"...","text":"..."}

fundflow/{code}.jsonl:
  {"date":"2026-07-05","content":"主力净流入: +1.2亿 超大单: +0.5亿 ..."}

consensus/{code}.jsonl:
  {"date":"2026-07-05","fiscalYear":"2026","analystCount":12,"eps":2.50,"pe":20.0,"peg":1.2}

announcements/{code}.jsonl:
  {"date":"2026-07-05","title":"关于控股股东减持计划的公告","type":"股东减持","pdf":"https://..."}

sectors/{source}_{type}.jsonl:
  {"date":"2026-07-05","snapshot":[
    {"name":"人工智能","changePct":3.2,"stockCount":82,"leader":"002230"},
    {"name":"新能源汽车","changePct":2.1,"stockCount":120,"leader":"300750"}]}
```

### 6.3 K-line 二进制格式

K线数据使用**固定宽度二进制格式**存储，每个 record 56 bytes，big-endian（Java ByteBuffer 默认）：

```
Offset  Size   Type     Field         说明
0       4      int32    trade_date    epoch days since 1970-01-01
4       8      float64  open          开盘价
12      8      float64  high          最高价
20      8      float64  low           最低价
28      8      float64  close         收盘价
36      8      int64    volume        成交量 (股)
44      8      float64  amount        成交额（万元，V101 起；旧版本为元）
52      4      float32  _reserved     保留
```

- 文件内 records 按 `trade_date` 升序排列
- 文件路径：`kline/{MARKET}/{code}.bin`
- 多周期：`{code}.bin`=日线，`{code}_W.bin`=周线，`{code}_M.bin`=月线
- 旧版 V1 (44 bytes/record) 透明兼容读取（amount 默认 0），upsert 时自动升级
- 读取方式：`ByteBuffer.allocate()` + `FileChannel.read()` → 二分搜索（避免 Windows MappedByteBuffer 文件锁）
- 写入方式：全量重写（读入 TreeMap 合并新旧 bars → TRUNCATE_EXISTING 写回整个文件）

### 6.4 文件生命周期

| 阶段 | 行为 | 触发 |
|------|------|------|
| 创建 | 首次 fetch 时创建 JSONL / binary | `append()` / `upsert()` |
| 追加 | 每次 fetch 追加新行 | `append()` |
| 查询 | 按 asOf 日期过滤 / 二分搜索 | `query(code, asOf)` |
| 清理 | 永不过期（按需可加 maxAge） | 手动 |
| 回放 | `query(code, backtestDate)` 返回 asOf 前的数据 | backtest |

### 6.5 板块时序采集

| 项目 | 说明 |
|------|------|
| 采集时机 | 每日 15:30（收盘后） |
| 采集机制 | `SectorCollector.collectAll()` 在 data.scheduler 中运行 |
| 数据源 | East Money 概念板块/行业排名 |
| 文件 | `sectors/eastmoney_concept.jsonl` + `sectors/eastmoney_industry.jsonl` |
| 分析用途 | 板块热度、持续性、轮动检测 |

---

## 七、Credibility 评分标准

| 分值 | 定义 | 典型来源 |
|------|------|---------|
| 9-10 | 一手/权威实时 | 巨潮公告、腾讯行情 |
| 7-8 | 权威第三方/本地持久化 | 东方财富数据中心、Infoway API、db-kline、缓存 |
| 5-6 | 可靠聚合 | 新浪/雅虎行情、财联社新闻 |
| 3-4 | 社区/非结构化 | 股吧帖子 |
| 1-2 | 衍生/推断 | 行业排名、资金流估算 |

---

## 八、API 路由

### 8.1 数据层

| 方法 | 路径 | 说明 |
|------|------|------|
| GET | `/api/quote/{code}` | 实时报价 |
| GET | `/api/quote/{code}/kline` | K线查询 |
| GET | `/api/cn/indicator/{code}/{name}` | 技术指标 (macd/rsi/kdj/boll/ma) |
| GET | `/api/sectors/trend?source=&type=&days=&topN=` | 板块趋势 |
| GET | `/api/data/stats` | 数据存储统计 |
| GET | `/api/data/freshness` | K线新鲜度 |
| POST | `/api/data/collect` | 触发采集 |

### 8.2 分析层

| 方法 | 路径 | 说明 |
|------|------|------|
| GET | `/api/analysis/{code}[/stream]` | 全量诊断 (SSE流式) |
| GET | `/api/analysis/{code}/history` | 诊断历史 |
| GET | `/api/analysis/{code}/report` | HTML报告 |
| GET | `/api/compare?codes=...` | 多股对比 |
| POST | `/api/diagnosis-replay/{code}` | 提交 LLM 历史重放（202 + runId；每交易日一次完整诊断） |
| POST | `/api/diagnosis-replay/batch/{market}` | 提交自选股批量重放（总预算 60 次诊断） |
| GET | `/api/diagnosis-replay/runs/{runId}` | 重放状态 + 结果 |
| GET | `/api/diagnosis-replay/runs/{runId}/csv` | 重放结果 CSV（成功结束后） |
| POST | `/api/diagnosis-replay/runs/{runId}/cancel` | 取消重放 |

### 8.3 存储/管理

| 方法 | 路径 | 说明 |
|------|------|------|
| GET | `/api/memory` | 反思记忆列表 |
| GET/DELETE | `/api/memory/{code}` | 查看/清除记忆 |
| POST | `/api/memory/{code}/reflect` | 手动触发反思 |
| GET | `/api/watchlist/{market}` | 自选列表 |
| GET/POST/DELETE | `/api/alerts` | 预警列表 / 新增 / 删除（`?code=` 缺省删全部） |

---

## 九、关键实现类

| 类 | 职责 | 位置 |
|---|------|------|
| `SourceAdapter` | SPI接口，定义fetch/name/topics/markets | `data-model/spi/` |
| `DataFeed` | 多源数据采集，failover/parallel策略 | `data-model/data/` |
| `TopicDataResolver` | 本地优先数据访问层，cache-or-fetch | `data-store/store/` |
| `DataSession` | 单次诊断的数据会话，持有 asOfDate + 缓存 | `data-store/store/` |
| `TopicNormalizer` | 多源合并/去重/排序 | `data-model/data/` |
| `KlineStore` | K线二进制存储引擎（56B/rec, big-endian, 二分搜索） | `data-store/db/` |
| `*Cache` (5个) | JSONL持久化（News/FundFlow/Consensus/Announcements/Sector） | `data-store/` |
| `DataCollector` | K线定时采集 | `data/db/` |
| `SectorCollector` | 板块定时采集 | `data/db/` |
| `MarketDataGateway` | 数据门面，组装 StockInfo + Enricher + Quote | `data/` |
| `AnalystHooks` / `AnalystSupport` | 分析师数据/LLM hooks 与组合执行壳（`dataSpecs()` 在 hooks 中） | `assess/analyst/` |
| `DataSpec` | 数据规格记录(topic, freshness, minItems, allowFetch) | `data-model/spi/` |
