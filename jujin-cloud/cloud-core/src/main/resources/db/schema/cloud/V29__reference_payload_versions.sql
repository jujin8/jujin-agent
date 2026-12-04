-- Phase 1b：reference.db 的 JSON payload 表与板块快照，统一带 ingest 版本。
CREATE TABLE IF NOT EXISTS cloud_news (
    code      VARCHAR(32) NOT NULL,
    as_of     DATE NOT NULL,
    id        VARCHAR(64) NOT NULL,
    payload   TEXT NOT NULL,
    ingest_id BIGINT NOT NULL,
    PRIMARY KEY (code, as_of, id, ingest_id)
);
CREATE INDEX IF NOT EXISTS idx_cloud_news_ingest ON cloud_news (ingest_id, as_of);

CREATE TABLE IF NOT EXISTS cloud_announcements (
    code      VARCHAR(32) NOT NULL,
    as_of     DATE NOT NULL,
    id        VARCHAR(64) NOT NULL,
    payload   TEXT NOT NULL,
    ingest_id BIGINT NOT NULL,
    PRIMARY KEY (code, as_of, id, ingest_id)
);
CREATE INDEX IF NOT EXISTS idx_cloud_ann_ingest ON cloud_announcements (ingest_id, as_of);

CREATE TABLE IF NOT EXISTS cloud_valuation (
    code      VARCHAR(32) NOT NULL,
    as_of     DATE NOT NULL,
    payload   TEXT NOT NULL,
    ingest_id BIGINT NOT NULL,
    PRIMARY KEY (code, as_of, ingest_id)
);
CREATE INDEX IF NOT EXISTS idx_cloud_valuation_ingest ON cloud_valuation (ingest_id, as_of);

CREATE TABLE IF NOT EXISTS cloud_margin (
    code      VARCHAR(32) NOT NULL,
    as_of     DATE NOT NULL,
    payload   TEXT NOT NULL,
    ingest_id BIGINT NOT NULL,
    PRIMARY KEY (code, as_of, ingest_id)
);
CREATE INDEX IF NOT EXISTS idx_cloud_margin_ingest ON cloud_margin (ingest_id, as_of);

CREATE TABLE IF NOT EXISTS cloud_fundflow (
    code      VARCHAR(32) NOT NULL,
    as_of     DATE NOT NULL,
    payload   TEXT NOT NULL,
    ingest_id BIGINT NOT NULL,
    PRIMARY KEY (code, as_of, ingest_id)
);
CREATE INDEX IF NOT EXISTS idx_cloud_fundflow_ingest ON cloud_fundflow (ingest_id, as_of);

CREATE TABLE IF NOT EXISTS cloud_consensus (
    code      VARCHAR(32) NOT NULL,
    as_of     DATE NOT NULL,
    payload   TEXT NOT NULL,
    ingest_id BIGINT NOT NULL,
    PRIMARY KEY (code, as_of, ingest_id)
);
CREATE INDEX IF NOT EXISTS idx_cloud_consensus_ingest ON cloud_consensus (ingest_id, as_of);

CREATE TABLE IF NOT EXISTS cloud_sector_snapshot (
    source      VARCHAR(32) NOT NULL,
    type        VARCHAR(32) NOT NULL,
    as_of       DATE NOT NULL,
    name        VARCHAR(128) NOT NULL,
    change_pct  DOUBLE PRECISION,
    stock_count INTEGER,
    leader      VARCHAR(128),
    ingest_id   BIGINT NOT NULL,
    PRIMARY KEY (source, type, as_of, name, ingest_id)
);
CREATE INDEX IF NOT EXISTS idx_cloud_sector_ingest
    ON cloud_sector_snapshot (ingest_id, source, type, as_of);

CREATE TABLE IF NOT EXISTS cloud_sector_heat (
    as_of     DATE NOT NULL,
    payload   TEXT NOT NULL,
    ingest_id BIGINT NOT NULL,
    PRIMARY KEY (as_of, ingest_id)
);
