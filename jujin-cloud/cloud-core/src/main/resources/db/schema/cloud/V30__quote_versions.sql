-- Phase 2：quote bars / adj_factor / daily_universe 的版本化共享数据面。
-- bars 按交易日分区；初始提供 default partition，后续按年/月滚动 attach。
CREATE TABLE IF NOT EXISTS cloud_bars (
    code      VARCHAR(32) NOT NULL,
    market    VARCHAR(8) NOT NULL,
    period    VARCHAR(2) NOT NULL,
    is_index  INTEGER NOT NULL,
    d         DATE NOT NULL,
    o         DOUBLE PRECISION NOT NULL,
    h         DOUBLE PRECISION NOT NULL,
    l         DOUBLE PRECISION NOT NULL,
    c         DOUBLE PRECISION NOT NULL,
    v         BIGINT NOT NULL DEFAULT 0,
    amt       DOUBLE PRECISION NOT NULL DEFAULT 0,
    ingest_id BIGINT NOT NULL,
    PRIMARY KEY (code, market, period, is_index, d, ingest_id)
) PARTITION BY RANGE (d);

CREATE TABLE IF NOT EXISTS cloud_bars_default PARTITION OF cloud_bars DEFAULT;
CREATE INDEX IF NOT EXISTS idx_cloud_bars_ingest_cross
    ON cloud_bars (ingest_id, market, period, is_index, d, code);

CREATE TABLE IF NOT EXISTS cloud_adj_factor (
    code      VARCHAR(32) NOT NULL,
    market    VARCHAR(8) NOT NULL,
    d         DATE NOT NULL,
    factor    DOUBLE PRECISION NOT NULL,
    ingest_id BIGINT NOT NULL,
    PRIMARY KEY (code, market, d, ingest_id)
);
CREATE INDEX IF NOT EXISTS idx_cloud_adj_ingest ON cloud_adj_factor (ingest_id, code, d);

CREATE TABLE IF NOT EXISTS cloud_daily_universe (
    code      VARCHAR(32) NOT NULL,
    market    VARCHAR(8) NOT NULL,
    as_of     DATE NOT NULL,
    is_st     INTEGER NOT NULL DEFAULT 0,
    tradeable INTEGER NOT NULL DEFAULT 1,
    liquid    INTEGER NOT NULL DEFAULT 0,
    ingest_id BIGINT NOT NULL,
    PRIMARY KEY (code, market, as_of, ingest_id)
);
CREATE INDEX IF NOT EXISTS idx_cloud_universe_ingest
    ON cloud_daily_universe (ingest_id, as_of);
