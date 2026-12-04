CREATE TABLE IF NOT EXISTS cloud_async_running (
    account_id  TEXT NOT NULL,
    session_id  TEXT NOT NULL,
    expires_at  BIGINT NOT NULL,
    PRIMARY KEY (account_id, session_id)
);
