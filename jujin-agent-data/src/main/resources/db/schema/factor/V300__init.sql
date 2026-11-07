-- ⚠️ 版本号段约定：本库只用 V300–V399。
-- 理由：_migrations 按**版本号**去重。旧迁移工具（H2→SQLite）会把多个库的脚本
-- 灌进同一个物理文件，若各库都从 V1 起，就会互相判成"重复版本 V1"。
-- 段位：quote 1xx / fundamental 2xx / factor 3xx / event 4xx / snapshot 5xx

-- factor.db —— 批量重算的派生值
-- 写者白名单：因子预计算（约 8 分钟，百万行）
-- 独立成库的理由：改因子口径只需重建这一个库（app_meta.caliber:factors），不动财报与行情。

CREATE TABLE IF NOT EXISTS precomputed_factors (
    code              TEXT NOT NULL,
    as_of             TEXT NOT NULL,        -- ISO 日期
    factors_json      TEXT NOT NULL,        -- 因子集合会演进 → 有意保留 JSON，不加列
    available_count   INTEGER NOT NULL DEFAULT 0,   -- 本次可用因子数（跳过分母为 0 的行）
    factor_count      INTEGER NOT NULL DEFAULT 0,   -- 2026-11-06 新增：总量，用于"因子不全"筛除
    caliber           TEXT,                 -- 计算口径指纹（改口径即变，用于失效判定）
    computed_at       TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (code, as_of)
) WITHOUT ROWID;

CREATE INDEX IF NOT EXISTS idx_pcf_asof  ON precomputed_factors(as_of, code);

CREATE TABLE IF NOT EXISTS tech_indicators (
    code              TEXT NOT NULL,
    as_of             TEXT NOT NULL,
    indicators_json   TEXT NOT NULL,
    caliber           TEXT,
    computed_at       TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (code, as_of)
) WITHOUT ROWID;

CREATE INDEX IF NOT EXISTS idx_ti_asof ON tech_indicators(as_of, code);
