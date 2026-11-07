-- ⚠️ 版本号段约定：本库只用 V100–V199。
-- 理由：_migrations 按**版本号**去重。旧迁移工具（H2→SQLite）会把多个库的脚本
-- 灌进同一个物理文件，若各库都从 V1 起，就会互相判成"重复版本 V1"。
-- 段位：quote 1xx / fundamental 2xx / factor 3xx / event 4xx / snapshot 5xx
--
-- **日期类型约定**（有意不统一，理由在数据量）：
--   * bar 级（bars / adj_factor，3712 万行）→ INTEGER epoch days：每行省 6 字节 ≈ 220 MB
--   * 日历级（market_context / daily_chunk 等千行级）→ TEXT ISO 日期：与 store 写入类型一致，
--     且可读、可直接比较排序


-- quote.db —— 日频行情（时序，全历史）
-- 写者白名单：K线采集 / 复权因子采集 / 择时派生
-- 这个库是"行情真相源"：bars 一旦有数据，daily_chunk 这份按日派生副本即退役。

-- 逐 bar 行情。WITHOUT ROWID：主键即聚簇索引，省一层间接。
CREATE TABLE IF NOT EXISTS bars (
    code    TEXT    NOT NULL,              -- 6 位代码
    period  TEXT    NOT NULL DEFAULT 'D',  -- D/W/M —— 周/月线由适配器写入，不再单独用文件后缀区分
    is_index INTEGER NOT NULL DEFAULT 0,   -- 1 = 指数（原 market/kline/<M>/index/ 子目录）
    d       INTEGER NOT NULL,              -- trade_date，epoch days（与旧 .bin 一致，无损互导）
    o       REAL    NOT NULL,
    h       REAL    NOT NULL,
    l       REAL    NOT NULL,
    c       REAL    NOT NULL,
    v       INTEGER NOT NULL DEFAULT 0,    -- 成交量（股）
    amt     REAL    NOT NULL DEFAULT 0,    -- 成交额（元）
    PRIMARY KEY (code, period, is_index, d)
) WITHOUT ROWID;

-- 横截面读：回测按交易日取全市场（实测 5000 只/日 = 20ms）。
-- 没有它，按日查询会退化成全表扫（3712 万行）。
CREATE INDEX IF NOT EXISTS idx_bars_d ON bars(is_index, period, d, code);

-- 复权因子（后复权口径的乘数）。
CREATE TABLE IF NOT EXISTS adj_factor (
    code    TEXT    NOT NULL,
    d       INTEGER NOT NULL,
    factor  REAL    NOT NULL,
    PRIMARY KEY (code, d)
) WITHOUT ROWID;

-- 市场择时/环境（派生自指数 bars，与源同库）。
CREATE TABLE IF NOT EXISTS market_context (
    as_of           TEXT    NOT NULL PRIMARY KEY,   -- ISO 日期（日历级用文本，见文件头约定）
    timing_score    REAL    NOT NULL DEFAULT 50,
    drawdown_60d    REAL    NOT NULL DEFAULT 0,
    trend_regime    INTEGER NOT NULL DEFAULT 1,
    benchmark_change REAL   NOT NULL DEFAULT 0,
    -- ⚠️ 兼容列（**第 3 步迁走**）：板块热度应归 snapshot.db.sector_heat（与源 sector_snapshot 同库）。
    -- 现在 SectorHeatService 仍写这里，所以先留列 —— 删列留给迁移那次一起做。
    sector_heat_json TEXT,
    computed_at     TIMESTAMP DEFAULT CURRENT_TIMESTAMP
);

-- 每日宇宙标记（原 daily_chunk 的 BLOB 快照，2026-11-06 改型）。
--
-- **它不是 bars 的重复副本**：OHLCV 只在 bars 里存一份，这里只存**派生标记**：
--   is_st      名称含 ST（来自股票名录，非行情）
--   tradeable  近 365 天有 ≥60 根 bar（长期停牌剔除）
--   liquid     近 20 日均成交额 > 1000 万
-- 三条都依赖**滚动窗口**，回测逐日重算代价太高（727 日 × 5500 只），所以预计算存下来。
-- 读的时候与 bars 合并成一行 —— 重复的是"日期索引"，不是"数据事实"。
CREATE TABLE IF NOT EXISTS daily_universe (
    code      TEXT    NOT NULL,
    as_of     TEXT    NOT NULL,            -- ISO 日期
    is_st     INTEGER NOT NULL DEFAULT 0,
    tradeable INTEGER NOT NULL DEFAULT 1,
    liquid    INTEGER NOT NULL DEFAULT 0,
    PRIMARY KEY (code, as_of)
) WITHOUT ROWID;

CREATE INDEX IF NOT EXISTS idx_universe_asof ON daily_universe(as_of);
