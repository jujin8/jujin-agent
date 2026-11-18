# 数据层稳定性设计（2026-08）

> 目标：**因子调整永不触发历史数据回填**。回填是一次性的历史欠账；日常维护只有增量采集与秒级重算。
> 原则：**只维护最基本数据，其余因子全部从基本数据派生**。

## 一、分层架构（L1 → L2）

```text
L1 基本数据（原始，需采集/回填）         L2 派生数据（可快速重放）
├── K 线（KlineStore 二进制）        ├── precomputed_factors（39 因子）
├── 财务数据（fin_data 表 / SQLite fundamental.db）       ├── daily_chunk（回测快照，预计算时重建）
├── 公告信息（announcements JSONL）  └── market_context（择时上下文，0 行遗留表——择时已由 daily_chunk 派生）
└── （新闻/资金流/板块——保留采集但不进因子）
```

- **L1 → L2 是纯数学变换**：因子/快照/上下文全部由 K 线与财务派生，`FactorPrecomputeService` 全量重算 ~1 分钟（5536 只 × 394 天实测）
- **增量同步**：`FactorPrecomputeService.sync()` 检测 L1→L2 日期缺口 → 增量预计算（每日采集后自动联动）
- **KlineStore.upsert 增量合并**：按日期去重、只补缺失——提高拉取深度不会重复写

## 二、基本数据清单（只需维护这三种）

| 数据 | 存储 | 维护方式 | 历史补齐成本 |
|---|---|---|---|
| **K 线** | `market/kline/{M}/{code}.bin`（56B/条） | 每日增量采集（`DataCollector`） | 全市场 800 根深拉 ~2-3 小时（一次性，之后自保持） |
| **财务数据** | SQLite `fundamental.db` 的 `fin_data`（按 code+report_date upsert） | 采集（财报全历史一次拉全） | 低 |
| **公告信息** | `market/announcements/*.jsonl` | 采集 | 低（当前无因子依赖，保留为基本数据） |

**K 线深度约定（2026-08 起）**：所有 K 线适配器统一拉 **800 根**——
覆盖因子引擎最大回看窗口 **250 根**（ROADMAP/HORIZON_DIST/WAVE_POSITION）+ 余量。
`DataReadinessChecker.MIN_BARS_MOMENTUM = 250` 与此对齐。

## 三、因子体系（39 个，全部基本数据派生）

### K 线派生（24 个）

- **动量**：MOMENTUM / REL_MOMENTUM / MOMENTUM_ACCEL / PRICE52W / VOLUME
- **艾古形态**：REVERSAL / ACCUMULATION / ROADMAP / PATTERN_123 / COUNTER_STRIKE / BEAR_STRIKE / VOL_PRICE_DIR / VOL_UNIFORM / BIDIR_DIVERGE / SELLER_OVERHANG / MOMENTUM_CLIMAX / HORIZON_DIST / CONSOL_ZONE / WAVE_POSITION
- **技术指标**：MACD_DIF / RSI / BOLL_PCT_B / BOLL_WIDTH

### 财务派生（15 个）

- **估值**：PE / PB / PS / DIVIDEND / PEG
- **质量**：ROE / GROSS_MARGIN / NET_MARGIN / STABILITY / TRUE_PROFIT / CASH_QUALITY / ASSET_TURNOVER
- **成长**：EPS_GROWTH / REV_GROWTH
- **健康/规模**：DEBT / CURRENT_RATIO / REVENUE_SCALE

## 四、已移除的时效性因子（2026-08，49 → 39）

| 时效数据源 | 移除因子 | 原因 |
|---|---|---|
| 打板/涨停（实时 API） | LIMIT_UP_HEAT / BREAK_RATE_FEAR / BOARD_HEIGHT / THEME_ALIGNMENT / MOMENTUM_MOOD_ADJUSTED | `REALTIME_ONLY` 无历史回放，回测无法用 |
| 板块热度（快照仅近端） | SECTOR_HEAT / MOMENTUM_LEADERSHIP / SECTOR_RS_ACCEL | 板块历史快照缺失 |
| 资金流 / 新闻 | FLOW / SENTIMENT | 缓存仅近端，历史缺失 |

配套：`FactorEngine` 删除 6 个数据服务注入；策略执行层板块补正/RS 监控传 null 禁用（回测与实时统一口径）；`StockScore` sentiment/flow 字段保留恒 50（API 契约不变）。

## 五、稳定性保证

1. **因子 = f(K线, 财务)**：调整因子 → L2 全量重算 ~1 分钟，**永不回填**
2. **K 线深度自保持**：采集统一 800 根（增量只补新日期）——历史欠账一次补齐后无需再回填
3. **回测与实时口径一致**：预计算（cacheOnly）与实时共用同一因子引擎，无数据源分叉
4. **幂等重放**：`POST /api/precompute/factor?from=X&to=Y` 可任意区间重算；daily_chunk 由预计算自动重建

## 六、数据源限流规则

- 统一由 `HttpExecutor` 按主机令牌桶限流；东财请求另经 `EastMoneyRateLimiter`（默认 1s 间隔）
- 每股之间 **200ms** 间隔（`DataBackfillService.API_DELAY_MS`）
- 失败自动降级：`DataFeed` 适配器链（腾讯前复权 → TickFlow → Sina/Yahoo）→ 本地日线派生周/月线
- 不可用的百度 K 线、mootdx TCP 已从代码与适配器链移除，不再作为兜底源

## 七、已知限制

- **板块/新闻/资金流历史快照缺失**：这些数据从采集日起才有，无法回溯——已从因子体系移除，保留采集入库（未来可选启用需自建历史）
- 全市场 800 根深拉是一次性成本（~2-3 小时后台），完成后数据层进入稳态
