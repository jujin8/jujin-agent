-- 共享因子/技术指标/每日快照/市场上下文。Cloud Worker 预计算写入，API/其它 Worker 读取。
CREATE TABLE IF NOT EXISTS cloud_factor (
    code            VARCHAR(32) NOT NULL,
    as_of           DATE NOT NULL,
    payload         TEXT NOT NULL,
    available_count INT NOT NULL DEFAULT 0,
    factor_count    INT NOT NULL DEFAULT 0,
    computed_at     BIGINT NOT NULL,
    PRIMARY KEY (code, as_of)
);
CREATE INDEX IF NOT EXISTS idx_cloud_factor_date ON cloud_factor (as_of);

CREATE TABLE IF NOT EXISTS cloud_tech (
    code        VARCHAR(32) NOT NULL,
    as_of       DATE NOT NULL,
    payload     TEXT NOT NULL,
    computed_at BIGINT NOT NULL,
    PRIMARY KEY (code, as_of)
);
CREATE INDEX IF NOT EXISTS idx_cloud_tech_date ON cloud_tech (as_of);

CREATE TABLE IF NOT EXISTS cloud_snapshot (
    as_of        DATE NOT NULL,
    code         VARCHAR(32) NOT NULL,
    is_st        BOOLEAN NOT NULL,
    tradeable    BOOLEAN NOT NULL,
    liquid       BOOLEAN NOT NULL,
    close_price  DOUBLE PRECISION NOT NULL,
    open_price   DOUBLE PRECISION NOT NULL,
    high_price   DOUBLE PRECISION NOT NULL,
    low_price    DOUBLE PRECISION NOT NULL,
    volume       BIGINT NOT NULL,
    amount       DOUBLE PRECISION NOT NULL,
    PRIMARY KEY (as_of, code)
);

CREATE TABLE IF NOT EXISTS cloud_market_context (
    as_of            DATE PRIMARY KEY,
    timing_score     DOUBLE PRECISION NOT NULL,
    drawdown_60d     DOUBLE PRECISION NOT NULL,
    trend_regime     INT NOT NULL,
    benchmark_change DOUBLE PRECISION NOT NULL,
    sector_heat      TEXT NOT NULL
);

CREATE TABLE IF NOT EXISTS cloud_caliber (
    db_name      VARCHAR(64) NOT NULL,
    caliber_key  VARCHAR(128) NOT NULL,
    value        TEXT NOT NULL,
    PRIMARY KEY (db_name, caliber_key)
);
