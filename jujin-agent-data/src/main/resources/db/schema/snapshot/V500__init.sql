-- ⚠️ 版本号段约定：本库只用 V500–V599。
-- 理由：_migrations 按**版本号**去重。旧迁移工具（H2→SQLite）会把多个库的脚本
-- 灌进同一个物理文件，若各库都从 V1 起，就会互相判成"重复版本 V1"。
-- 段位：quote 1xx / fundamental 2xx / factor 3xx / event 4xx / snapshot 5xx

-- snapshot.db —— 日频横截面快照（每日收盘后一次全市场写入）
-- 写者白名单：估值/两融/资金流/一致预期/板块采集，以及板块热度派生
-- 保留期 250 日（按 as_of 删除）—— 快照看的是近期，全历史没有价值
-- 与 quote.db 的区别：这里按 (code, as_of) 单点写，不做时序累加

CREATE TABLE IF NOT EXISTS valuation (
    code    TEXT NOT NULL,
    as_of   TEXT NOT NULL,                  -- ISO 日期
    payload TEXT NOT NULL,                  -- 原始一行 JSON（与旧 JSONL 完全同构，读取侧零改动）
    PRIMARY KEY (code, as_of)
) WITHOUT ROWID;

CREATE TABLE IF NOT EXISTS margin (
    code    TEXT NOT NULL,
    as_of   TEXT NOT NULL,
    payload TEXT NOT NULL,
    PRIMARY KEY (code, as_of)
) WITHOUT ROWID;

CREATE TABLE IF NOT EXISTS fundflow (
    code    TEXT NOT NULL,
    as_of   TEXT NOT NULL,
    payload TEXT NOT NULL,
    PRIMARY KEY (code, as_of)
) WITHOUT ROWID;

CREATE TABLE IF NOT EXISTS consensus (
    code    TEXT NOT NULL,
    as_of   TEXT NOT NULL,
    payload TEXT NOT NULL,
    PRIMARY KEY (code, as_of)
) WITHOUT ROWID;

CREATE INDEX IF NOT EXISTS idx_valuation_asof ON valuation(as_of);
CREATE INDEX IF NOT EXISTS idx_margin_asof ON margin(as_of);
CREATE INDEX IF NOT EXISTS idx_fundflow_asof ON fundflow(as_of);
CREATE INDEX IF NOT EXISTS idx_consensus_asof ON consensus(as_of);

-- 板块快照：source(东财/同花顺) × type(industry/concept) × as_of × name
CREATE TABLE IF NOT EXISTS sector_snapshot (
    source      TEXT NOT NULL,
    type        TEXT NOT NULL,
    as_of       TEXT NOT NULL,
    name        TEXT NOT NULL,
    change_pct  REAL,
    stock_count INTEGER,
    leader      TEXT,
    PRIMARY KEY (source, type, as_of, name)
) WITHOUT ROWID;

CREATE INDEX IF NOT EXISTS idx_sector_asof ON sector_snapshot(as_of, source, type);

-- 板块热度：**派生自 sector_snapshot，故意同库** —— 重建顺序错了（先算热度后采板块）
-- 会在同一个库里立刻暴露，而不是跨库静默空值。
CREATE TABLE IF NOT EXISTS sector_heat (
    as_of       TEXT NOT NULL PRIMARY KEY,
    payload     TEXT NOT NULL                -- JSON：板块 → 热度分
);
