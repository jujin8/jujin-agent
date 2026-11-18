-- 回测 / 批量评分 / 预计算 / 数据回填的跨副本状态。
CREATE TABLE IF NOT EXISTS cloud_job (
    job_id      VARCHAR(96) PRIMARY KEY,
    kind        VARCHAR(32) NOT NULL,
    state       VARCHAR(16) NOT NULL,
    percent     INT NOT NULL DEFAULT 0,
    message     TEXT,
    data        TEXT,
    updated_at  BIGINT NOT NULL,
    version     BIGINT NOT NULL DEFAULT 1
);
CREATE INDEX IF NOT EXISTS idx_cloud_job_kind_updated
    ON cloud_job (kind, updated_at DESC);
