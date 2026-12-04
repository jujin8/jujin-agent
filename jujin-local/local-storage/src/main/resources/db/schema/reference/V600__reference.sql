-- ⚠️ 版本号段约定：reference 库只用 V600–V699。
-- 段位：quote 1xx / factor 3xx / reference 6xx
--
-- reference.db —— 原 fundamental / event / snapshot 三库合并（2026-11 四库布局）。
-- 表与列/索引/主键语义与 V200/V400/V500 逐字一致；旧库文件不会被自动迁移，
-- 启动时检测到旧布局会硬失败并提示用 scripts/migrate-four-db.sh 在副本上迁移。
--
-- 写者白名单：财报采集 / 新闻公告采集 / 估值·两融·资金流·一致预期·板块采集。
-- 保留期：event/snapshot 由各采集器按 250 日清理；fin_data 全历史。

-- ── 原 fundamental.db（V200）─────────────────────────────────
CREATE TABLE IF NOT EXISTS fin_data (
    code            TEXT NOT NULL,
    report_date     TEXT NOT NULL,          -- ISO 日期
    period_type     TEXT,                   -- Q1/H1/Q3/FY
    announce_date   TEXT,                   -- 真实披露日；null = 估算回退
    revenue         REAL,
    net_profit      REAL,
    roe             REAL,
    eps             REAL,
    bps             REAL,
    gross_margin    REAL,
    net_margin      REAL,
    debt_ratio      REAL,
    current_ratio   REAL,
    revenue_yoy     REAL,
    profit_yoy      REAL,
    op_cf_ps        REAL,
    total_assets    REAL,
    total_equity    REAL,
    fetched_at      TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (code, report_date)
) WITHOUT ROWID;

CREATE INDEX IF NOT EXISTS idx_fin_date ON fin_data(report_date);
CREATE INDEX IF NOT EXISTS idx_fin_period ON fin_data(period_type, report_date);

-- ── 原 event.db（V400）──────────────────────────────────────
CREATE TABLE IF NOT EXISTS news (
    code    TEXT NOT NULL,
    as_of   TEXT NOT NULL,                  -- 采集/发布日（ISO）
    id      TEXT NOT NULL,                  -- sha1(payload) 前 16 位
    payload TEXT NOT NULL,                  -- 原始一行 JSON
    PRIMARY KEY (code, as_of, id)
) WITHOUT ROWID;

CREATE INDEX IF NOT EXISTS idx_news_asof ON news(as_of);

CREATE TABLE IF NOT EXISTS announcements (
    code    TEXT NOT NULL,
    as_of   TEXT NOT NULL,
    id      TEXT NOT NULL,
    payload TEXT NOT NULL,
    PRIMARY KEY (code, as_of, id)
) WITHOUT ROWID;

CREATE INDEX IF NOT EXISTS idx_ann_asof ON announcements(as_of);

-- ── 原 snapshot.db（V500）───────────────────────────────────
CREATE TABLE IF NOT EXISTS valuation (
    code    TEXT NOT NULL,
    as_of   TEXT NOT NULL,
    payload TEXT NOT NULL,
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

CREATE TABLE IF NOT EXISTS sector_heat (
    as_of       TEXT NOT NULL PRIMARY KEY,
    payload     TEXT NOT NULL                -- JSON：板块 → 热度分
);
