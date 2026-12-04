-- 基础设施调度：副本级选主租约 + 任务级互斥/run 账本。
CREATE TABLE IF NOT EXISTS cloud_scheduler_lease (
    lease_id    VARCHAR(32) PRIMARY KEY,
    owner       VARCHAR(160) NOT NULL,
    expires_at  BIGINT NOT NULL
);

-- 同一 job 同时只能有一个 owner；expires_at 让崩溃副本的锁可以被动接管。
CREATE TABLE IF NOT EXISTS cloud_scheduler_job_lock (
    job         VARCHAR(64) PRIMARY KEY,
    owner       VARCHAR(160) NOT NULL,
    run_id      VARCHAR(160) NOT NULL,
    expires_at  BIGINT NOT NULL
);

-- run 账本跨副本可见：/api/scheduler 用它回答"另一个副本跑到哪了"。
CREATE TABLE IF NOT EXISTS cloud_scheduler_run (
    job         VARCHAR(64) NOT NULL,
    run_id      VARCHAR(160) NOT NULL,
    owner       VARCHAR(160) NOT NULL,
    started_at  BIGINT NOT NULL,
    finished_at BIGINT,
    status      VARCHAR(16) NOT NULL,
    error       TEXT,
    PRIMARY KEY (job, run_id)
);

CREATE INDEX IF NOT EXISTS idx_cloud_scheduler_run_started
    ON cloud_scheduler_run (started_at DESC);
