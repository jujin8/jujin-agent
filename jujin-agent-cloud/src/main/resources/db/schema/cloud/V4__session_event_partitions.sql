-- 应用层按月分区 + 归档（H2/Postgres 均可运行的普通表）。
-- V3 的 cloud_session_event 只作为旧数据入口；新事件写 cloud_session_event_YYYYMM。
CREATE TABLE IF NOT EXISTS cloud_session_event_partition (
    partition_month VARCHAR(6) PRIMARY KEY,
    created_at  BIGINT NOT NULL
);

CREATE TABLE IF NOT EXISTS cloud_session_event_archive (
    account_id  TEXT NOT NULL,
    session_id  TEXT NOT NULL,
    seq         BIGINT NOT NULL,
    type        TEXT NOT NULL,
    at          BIGINT NOT NULL,
    data        TEXT NOT NULL,
    archived_at BIGINT NOT NULL,
    PRIMARY KEY (account_id, session_id, seq)
);
