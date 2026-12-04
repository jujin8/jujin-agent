-- Phase 3：factor.db (v2 compact payload) 的版本化导入与共享读取。
CREATE TABLE IF NOT EXISTS cloud_factor_key (
    kind VARCHAR(16) NOT NULL,
    id   INTEGER NOT NULL,
    name VARCHAR(128) NOT NULL,
    PRIMARY KEY (kind, id),
    UNIQUE (kind, name)
);

CREATE TABLE IF NOT EXISTS cloud_factor_v2 (
    code           VARCHAR(32) NOT NULL,
    as_of          DATE NOT NULL,
    format_version INTEGER NOT NULL,
    payload        BYTEA NOT NULL,
    available_count INTEGER NOT NULL DEFAULT 0,
    factor_count   INTEGER NOT NULL DEFAULT 0,
    ingest_id      BIGINT NOT NULL,
    PRIMARY KEY (code, as_of, ingest_id)
);
CREATE INDEX IF NOT EXISTS idx_cloud_factor_v2_ingest
    ON cloud_factor_v2 (ingest_id, as_of, code);

CREATE TABLE IF NOT EXISTS cloud_tech_v2 (
    code           VARCHAR(32) NOT NULL,
    as_of          DATE NOT NULL,
    format_version INTEGER NOT NULL,
    payload        BYTEA NOT NULL,
    ingest_id      BIGINT NOT NULL,
    PRIMARY KEY (code, as_of, ingest_id)
);
CREATE INDEX IF NOT EXISTS idx_cloud_tech_v2_ingest
    ON cloud_tech_v2 (ingest_id, as_of, code);
