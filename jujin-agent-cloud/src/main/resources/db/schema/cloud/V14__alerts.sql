CREATE TABLE IF NOT EXISTS cloud_alert (
    account_id VARCHAR(64) PRIMARY KEY,
    alerts     TEXT        NOT NULL,
    updated_at TIMESTAMP   DEFAULT CURRENT_TIMESTAMP
);
