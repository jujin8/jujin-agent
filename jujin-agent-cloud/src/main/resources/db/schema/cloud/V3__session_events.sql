-- 多副本并发写：事件从单行 JSONL 拆成逐事件行，seq 由会话行锁分配。
CREATE TABLE IF NOT EXISTS cloud_session_event (
    account_id  TEXT NOT NULL,
    session_id  TEXT NOT NULL,
    seq         BIGINT NOT NULL,
    type        TEXT NOT NULL,
    at          BIGINT NOT NULL,
    data        TEXT NOT NULL,
    PRIMARY KEY (account_id, session_id, seq)
);

CREATE INDEX IF NOT EXISTS idx_cloud_session_event_order
    ON cloud_session_event(account_id, session_id, seq);
