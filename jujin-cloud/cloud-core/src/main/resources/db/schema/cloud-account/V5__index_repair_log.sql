CREATE TABLE IF NOT EXISTS index_repair_log (
    account_id       VARCHAR(64)  NOT NULL,
    run_id           VARCHAR(64)  NOT NULL,
    created_at       BIGINT       NOT NULL,
    action_no        INTEGER      NOT NULL,
    applied          BOOLEAN      NOT NULL DEFAULT TRUE,
    action_code      VARCHAR(64)  NOT NULL,
    object_key       VARCHAR(512),
    detail           TEXT,
    remaining_issues INTEGER      NOT NULL DEFAULT 0,
    PRIMARY KEY (account_id, run_id, action_no)
);
CREATE INDEX IF NOT EXISTS idx_index_repair_log_run
    ON index_repair_log(account_id, created_at);
