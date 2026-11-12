CREATE TABLE IF NOT EXISTS cloud_turn_queue_state (
    account_id TEXT NOT NULL,
    session_id TEXT NOT NULL,
    paused     INTEGER NOT NULL DEFAULT 0,
    next_pos   BIGINT NOT NULL DEFAULT 1,
    front_pos  BIGINT NOT NULL DEFAULT 0,
    PRIMARY KEY (account_id, session_id)
);

CREATE TABLE IF NOT EXISTS cloud_turn_queue (
    account_id TEXT NOT NULL,
    session_id TEXT NOT NULL,
    pos        BIGINT NOT NULL,
    message    TEXT NOT NULL,
    hitl       INTEGER NOT NULL DEFAULT 0,
    at         BIGINT NOT NULL,
    written    INTEGER NOT NULL DEFAULT 0,
    PRIMARY KEY (account_id, session_id, pos)
);

CREATE TABLE IF NOT EXISTS cloud_steer_state (
    account_id TEXT NOT NULL,
    session_id TEXT NOT NULL,
    next_pos   BIGINT NOT NULL DEFAULT 1,
    PRIMARY KEY (account_id, session_id)
);

CREATE TABLE IF NOT EXISTS cloud_steer_note (
    account_id TEXT NOT NULL,
    session_id TEXT NOT NULL,
    id         TEXT NOT NULL,
    pos        BIGINT NOT NULL,
    text       TEXT NOT NULL,
    PRIMARY KEY (account_id, session_id, id)
);

CREATE INDEX IF NOT EXISTS idx_cloud_steer_order
    ON cloud_steer_note(account_id, session_id, pos);
