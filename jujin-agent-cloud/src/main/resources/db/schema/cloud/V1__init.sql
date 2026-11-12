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
