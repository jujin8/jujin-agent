-- 公共数据版本化导入的第一批：reference.fin_data。
CREATE TABLE IF NOT EXISTS cloud_data_ingest (
    ingest_id    BIGSERIAL PRIMARY KEY,
    dataset      VARCHAR(128) NOT NULL,
    source       VARCHAR(512),
    checksum     VARCHAR(128),
    status       VARCHAR(16) NOT NULL,
    row_count    BIGINT NOT NULL DEFAULT 0,
    min_key      TEXT,
    max_key      TEXT,
    data_version VARCHAR(128),
    started_at   BIGINT NOT NULL,
    completed_at BIGINT,
    error        TEXT
);
CREATE INDEX IF NOT EXISTS idx_cloud_data_ingest_dataset
    ON cloud_data_ingest (dataset, ingest_id DESC);

CREATE TABLE IF NOT EXISTS cloud_data_version (
    dataset          VARCHAR(128) PRIMARY KEY,
    active_ingest_id BIGINT NOT NULL,
    data_version     VARCHAR(128) NOT NULL,
    promoted_at      BIGINT NOT NULL
);

CREATE TABLE IF NOT EXISTS cloud_fin_data (
    code           VARCHAR(32) NOT NULL,
    report_date    DATE NOT NULL,
    announce_date  DATE,
    revenue        DOUBLE PRECISION,
    net_profit     DOUBLE PRECISION,
    roe            DOUBLE PRECISION,
    eps            DOUBLE PRECISION,
    bps            DOUBLE PRECISION,
    gross_margin   DOUBLE PRECISION,
    net_margin     DOUBLE PRECISION,
    debt_ratio     DOUBLE PRECISION,
    current_ratio  DOUBLE PRECISION,
    revenue_yoy    DOUBLE PRECISION,
    profit_yoy     DOUBLE PRECISION,
    op_cf_ps       DOUBLE PRECISION,
    total_assets   DOUBLE PRECISION,
    total_equity   DOUBLE PRECISION,
    ingest_id      BIGINT NOT NULL,
    PRIMARY KEY (code, report_date, ingest_id)
);
CREATE INDEX IF NOT EXISTS idx_cloud_fin_data_ingest_date
    ON cloud_fin_data (ingest_id, report_date);
