
CREATE TABLE IF NOT EXISTS cloud_approval_grant (
    account_id  TEXT NOT NULL,
    session_id  TEXT NOT NULL,
    tool        TEXT NOT NULL,
    created_at  BIGINT NOT NULL,
    PRIMARY KEY (account_id, session_id, tool)
);
