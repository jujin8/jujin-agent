-- 长任务 run 账本：cloud 多副本共享，避免“提交在 A、查询在 B”查不到。
CREATE TABLE IF NOT EXISTS cloud_run (
    run_id       VARCHAR(64) PRIMARY KEY,
    account_id   VARCHAR(64) NOT NULL,
    kind         VARCHAR(64) NOT NULL,
    title        VARCHAR(256) NOT NULL,
    status       VARCHAR(16) NOT NULL,
    created_at   BIGINT NOT NULL,
    started_at   BIGINT,
    finished_at  BIGINT,
    current_step VARCHAR(128),
    steps_done   INT NOT NULL DEFAULT 0,
    summary      TEXT,
    error        TEXT
);

CREATE INDEX IF NOT EXISTS idx_cloud_run_account_created
    ON cloud_run (account_id, created_at DESC);
CREATE INDEX IF NOT EXISTS idx_cloud_run_status
    ON cloud_run (status);
