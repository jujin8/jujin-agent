-- 多副本一轮对话的运行态：会话闸 + 取消标记 + 看门狗通知标记。
CREATE TABLE IF NOT EXISTS cloud_turn_lease (
    account_id       TEXT NOT NULL,
    session_id       TEXT NOT NULL,
    generation       BIGINT NOT NULL DEFAULT 0,
    expires_at       BIGINT NOT NULL DEFAULT 0,
    cancel_requested INTEGER NOT NULL DEFAULT 0,
    stall_notified   INTEGER NOT NULL DEFAULT 0,
    updated_at       BIGINT NOT NULL DEFAULT 0,
    PRIMARY KEY (account_id, session_id)
);
