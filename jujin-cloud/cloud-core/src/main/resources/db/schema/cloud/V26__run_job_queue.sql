-- durable run dispatch：API 入队，Cloud Worker 用 SKIP LOCKED 领取。
-- 这是执行队列，不是 run 的可观察账本；状态仍在 cloud_run。
CREATE TABLE IF NOT EXISTS cloud_run_job (
    run_id       VARCHAR(64) PRIMARY KEY,
    kind         VARCHAR(64) NOT NULL,
    account_id   VARCHAR(64) NOT NULL,
    payload      TEXT NOT NULL,
    state        VARCHAR(16) NOT NULL,
    attempts     INT NOT NULL DEFAULT 0,
    available_at BIGINT NOT NULL,
    lease_owner  VARCHAR(160),
    lease_until  BIGINT,
    last_error   TEXT,
    created_at   BIGINT NOT NULL,
    updated_at   BIGINT NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_cloud_run_job_claim
    ON cloud_run_job (kind, state, available_at, lease_until);
CREATE INDEX IF NOT EXISTS idx_cloud_run_job_account
    ON cloud_run_job (account_id, created_at DESC);
