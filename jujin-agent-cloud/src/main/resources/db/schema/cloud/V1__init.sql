-- cloud profile: 共享 Postgres + 共享 schema，每表带 account_id。
-- 本文件只负责建表；业务语义在端口实现中，本地 SQLite/JSON 实现不变。

CREATE TABLE IF NOT EXISTS cloud_watchlist (
    account_id  TEXT NOT NULL,
    market      TEXT NOT NULL,
    stocks      TEXT NOT NULL,
    updated_at  BIGINT NOT NULL,
    PRIMARY KEY (account_id, market)
);

CREATE TABLE IF NOT EXISTS cloud_portfolio (
    account_id  TEXT PRIMARY KEY,
    payload     TEXT NOT NULL,
    updated_at  BIGINT NOT NULL
);

CREATE TABLE IF NOT EXISTS cloud_memory (
    account_id  TEXT PRIMARY KEY,
    entries     TEXT NOT NULL,
    updated_at  BIGINT NOT NULL
);

CREATE TABLE IF NOT EXISTS cloud_session (
    account_id   TEXT NOT NULL,
    session_id   TEXT NOT NULL,
    events       TEXT NOT NULL,
    meta         TEXT,
    queue        TEXT,
    live_at      BIGINT NOT NULL DEFAULT 0,
    progress_at  BIGINT NOT NULL DEFAULT 0,
    seq          BIGINT NOT NULL DEFAULT 0,
    updated_at   BIGINT NOT NULL,
    PRIMARY KEY (account_id, session_id)
);

CREATE TABLE IF NOT EXISTS cloud_user_profile (
    user_id     TEXT PRIMARY KEY,
    payload     TEXT NOT NULL,
    updated_at  BIGINT NOT NULL
);

CREATE TABLE IF NOT EXISTS cloud_account (
    account_id   TEXT PRIMARY KEY,
    user_id      TEXT NOT NULL,
    account_name TEXT NOT NULL,
    default_market TEXT NOT NULL,
    updated_at   BIGINT NOT NULL
);

CREATE TABLE IF NOT EXISTS cloud_schedule (
    account_id             TEXT NOT NULL,
    id                     TEXT NOT NULL,
    name                   TEXT NOT NULL,
    prompt                 TEXT NOT NULL,
    cron                   TEXT NOT NULL,
    next_fire_at           BIGINT NOT NULL DEFAULT 0,
    paused                 INTEGER NOT NULL DEFAULT 0,
    created_at             BIGINT NOT NULL,
    last_fired_at          BIGINT NOT NULL DEFAULT 0,
    last_status            TEXT,
    last_error             TEXT,
    condition              TEXT NOT NULL DEFAULT 'ALWAYS',
    silent_when_unchanged  INTEGER NOT NULL DEFAULT 1,
    last_result_hash       TEXT,
    last_data_signature    TEXT,
    PRIMARY KEY (account_id, id)
);

CREATE TABLE IF NOT EXISTS cloud_schedule_run (
    id                 TEXT PRIMARY KEY,
    account_id         TEXT NOT NULL,
    schedule_id        TEXT NOT NULL,
    fired_at           BIGINT NOT NULL,
    finished_at        BIGINT NOT NULL DEFAULT 0,
    ok                 INTEGER NOT NULL DEFAULT 0,
    result_text        TEXT,
    error              TEXT,
    status             TEXT NOT NULL,
    heartbeat_at       BIGINT NOT NULL DEFAULT 0,
    silent             INTEGER NOT NULL DEFAULT 0,
    skipped_reason     TEXT
);

CREATE TABLE IF NOT EXISTS cloud_diagnosis (
    account_id   TEXT NOT NULL,
    market       TEXT NOT NULL,
    code         TEXT NOT NULL,
    style        TEXT NOT NULL,
    date         TEXT NOT NULL,
    fingerprint  TEXT,
    kind         TEXT NOT NULL,
    payload      TEXT NOT NULL,
    ts           BIGINT NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_cloud_diagnosis_lookup
    ON cloud_diagnosis(account_id, code, market, style, kind, ts);
CREATE INDEX IF NOT EXISTS idx_cloud_diagnosis_range
    ON cloud_diagnosis(account_id, kind, date);
