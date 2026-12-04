-- ⚠️ 版本号段约定：本库只用 V300–V399。
-- 段位：quote 1xx / factor 3xx / reference 6xx
--
-- V301 —— 因子/技术指标的**紧凑二进制**存储（v2）。旧 JSON 表原样保留：
-- 默认仍写旧表（factor.store.write=json），读默认 auto（v2 优先、缺失回落 JSON）。
-- 这样迁移可以按副本逐步推进，回滚只需要把配置切回 json。

-- 因子/技术指标名称 → 稳定整数 id。id 一旦分配就不再变化，
-- 换机器/换库副本时名称与 id 的对应关系可以独立比对。
CREATE TABLE IF NOT EXISTS factor_key_catalog (
    kind TEXT NOT NULL,                 -- 'factor' | 'tech'
    id   INTEGER NOT NULL,              -- 从 1 起
    name TEXT NOT NULL,
    PRIMARY KEY (kind, id),
    UNIQUE (kind, name)
) WITHOUT ROWID;

-- 因子 v2：payload 是 FactorCompactCodec v1 的二进制（位图 + zigzag varint，6 位小数）。
-- available_count / factor_count 与旧表同义（可用因子数 / 因子总量）。
CREATE TABLE IF NOT EXISTS precomputed_factors_v2 (
    code            TEXT NOT NULL,
    as_of           TEXT NOT NULL,          -- ISO 日期，与旧表同口径
    format_version  INTEGER NOT NULL,       -- payload 编码版本（当前 1）
    payload         BLOB NOT NULL,
    available_count INTEGER NOT NULL DEFAULT 0,
    factor_count    INTEGER NOT NULL DEFAULT 0,
    computed_at     TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (code, as_of)
) WITHOUT ROWID;

CREATE INDEX IF NOT EXISTS idx_pcf_v2_asof ON precomputed_factors_v2(as_of, code);

-- 技术指标 v2：同一套编解码，kind='tech' 的 catalog。
CREATE TABLE IF NOT EXISTS tech_indicators_v2 (
    code            TEXT NOT NULL,
    as_of           TEXT NOT NULL,
    format_version  INTEGER NOT NULL,
    payload         BLOB NOT NULL,
    computed_at     TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (code, as_of)
) WITHOUT ROWID;

CREATE INDEX IF NOT EXISTS idx_ti_v2_asof ON tech_indicators_v2(as_of, code);
