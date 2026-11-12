CREATE TABLE IF NOT EXISTS cloud_node_detail (
    account_id VARCHAR(64) NOT NULL,
    code       VARCHAR(16) NOT NULL,
    market     VARCHAR(8)  NOT NULL,
    as_of      DATE        NOT NULL,
    style      VARCHAR(32) NOT NULL,
    mode       VARCHAR(16) NOT NULL,
    payload    TEXT        NOT NULL,
    updated_at TIMESTAMP   DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (account_id, code, market, as_of, style, mode)
);
CREATE INDEX IF NOT EXISTS idx_cloud_node_detail_account
    ON cloud_node_detail(account_id, as_of);
