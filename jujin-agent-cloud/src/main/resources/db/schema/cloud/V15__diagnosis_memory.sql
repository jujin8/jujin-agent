CREATE TABLE IF NOT EXISTS cloud_diagnosis_memory (
    account_id    VARCHAR(64) NOT NULL,
    ticker        VARCHAR(16) NOT NULL,
    invest_style  VARCHAR(32) NOT NULL DEFAULT '',
    market        VARCHAR(8)  NOT NULL,
    as_of         VARCHAR(16) NOT NULL,
    decision      VARCHAR(16),
    confidence    INTEGER     NOT NULL DEFAULT 0,
    position      INTEGER     NOT NULL DEFAULT 0,
    reasoning     TEXT,
    pending       BOOLEAN     NOT NULL DEFAULT FALSE,
    raw_return    VARCHAR(32),
    alpha_return  VARCHAR(32),
    holding_days  VARCHAR(16),
    reflection    TEXT,
    reports_json  TEXT,
    importance    INTEGER     NOT NULL DEFAULT 3,
    expires_at    VARCHAR(16),
    caliber       VARCHAR(128),
    updated_at    TIMESTAMP   DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (account_id, ticker, invest_style)
);
CREATE INDEX IF NOT EXISTS idx_cloud_diag_memory_account
    ON cloud_diagnosis_memory(account_id, as_of);

CREATE TABLE IF NOT EXISTS cloud_diagnosis_reflection (
    account_id VARCHAR(64) PRIMARY KEY,
    payload    TEXT        NOT NULL,
    updated_at TIMESTAMP   DEFAULT CURRENT_TIMESTAMP
);
