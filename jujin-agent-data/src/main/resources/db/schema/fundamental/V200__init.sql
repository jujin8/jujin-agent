-- ⚠️ 版本号段约定：本库只用 V200–V299。
-- 理由：_migrations 按**版本号**去重。旧迁移工具（H2→SQLite）会把多个库的脚本
-- 灌进同一个物理文件，若各库都从 V1 起，就会互相判成"重复版本 V1"。
-- 段位：quote 1xx / fundamental 2xx / factor 3xx / event 4xx / snapshot 5xx

-- fundamental.db —— 季频财报（只管"公司报了什么"）
-- 写者白名单：财报采集
-- 与 factor.db 分开：财报是"上游事实"，因子是"本地派生"；改因子口径不该动这里。

CREATE TABLE IF NOT EXISTS fin_data (
    code            TEXT NOT NULL,
    report_date     TEXT NOT NULL,          -- ISO 日期
    period_type     TEXT,                   -- Q1/H1/Q3/FY —— 2026-11-06 新增
                                            --   原来靠"月份猜报告期"，遇更正公告/追溯调整就错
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
