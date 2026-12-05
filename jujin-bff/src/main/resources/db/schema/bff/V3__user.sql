CREATE TABLE IF NOT EXISTS bff_user (
    user_id TEXT PRIMARY KEY,
    account_id TEXT NOT NULL,
    username TEXT NOT NULL UNIQUE,
    password_hash TEXT NOT NULL,
    created_at TIMESTAMPTZ NOT NULL
);
