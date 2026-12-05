-- BFF wallet / bill / topup 基础表。
CREATE TABLE IF NOT EXISTS bff_wallet (
    account_id TEXT PRIMARY KEY,
    currency TEXT NOT NULL DEFAULT 'CNY',
    balance NUMERIC(20,8) NOT NULL DEFAULT 0,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE IF NOT EXISTS bff_wallet_tx (
    id TEXT PRIMARY KEY,
    account_id TEXT NOT NULL,
    type TEXT NOT NULL,
    amount NUMERIC(20,8) NOT NULL,
    currency TEXT NOT NULL,
    balance_after NUMERIC(20,8) NOT NULL,
    reference TEXT,
    created_at TIMESTAMPTZ NOT NULL
);

CREATE UNIQUE INDEX IF NOT EXISTS uq_bff_wallet_tx_ref
    ON bff_wallet_tx(account_id, reference)
    WHERE reference IS NOT NULL AND reference <> '';

CREATE TABLE IF NOT EXISTS bff_bill (
    id TEXT PRIMARY KEY,
    user_id TEXT NOT NULL,
    account_id TEXT NOT NULL,
    session_id TEXT NOT NULL,
    turn_id TEXT NOT NULL,
    amount NUMERIC(20,8) NOT NULL DEFAULT 0,
    currency TEXT NOT NULL DEFAULT 'CNY',
    status TEXT NOT NULL DEFAULT 'PENDING',
    created_at TIMESTAMPTZ NOT NULL,
    settled_at TIMESTAMPTZ,
    attempts INT NOT NULL DEFAULT 0,
    next_attempt_at TIMESTAMPTZ,
    last_error TEXT NOT NULL DEFAULT '',
    UNIQUE(session_id, turn_id)
);

CREATE INDEX IF NOT EXISTS idx_bff_bill_pending
    ON bff_bill(status, next_attempt_at);

CREATE TABLE IF NOT EXISTS bff_topup (
    id TEXT PRIMARY KEY,
    account_id TEXT NOT NULL,
    amount NUMERIC(20,8) NOT NULL,
    currency TEXT NOT NULL DEFAULT 'CNY',
    status TEXT NOT NULL DEFAULT 'PENDING',
    idempotency_key TEXT NOT NULL,
    provider_ref TEXT,
    created_at TIMESTAMPTZ NOT NULL,
    paid_at TIMESTAMPTZ,
    UNIQUE(account_id, idempotency_key)
);
