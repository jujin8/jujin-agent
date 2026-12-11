-- BFF V9 baseline：钱包、账单、充值、认证、支付回调幂等账本。
-- 这是当前唯一基线；V1–V8 已合并删除。后续 schema 变更必须新增 V10+，
-- 不要修改本文件（已应用 V9 的数据库会校验 checksum）。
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
CREATE INDEX IF NOT EXISTS idx_bff_wallet_tx_account_created
    ON bff_wallet_tx(account_id, created_at DESC);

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
    timed_out_at TIMESTAMPTZ,
    alert_status VARCHAR(16) NOT NULL DEFAULT 'NONE',
    alert_attempts INTEGER NOT NULL DEFAULT 0,
    alert_error TEXT,
    alert_next_attempt_at TIMESTAMPTZ,
    alert_sent_at TIMESTAMPTZ,
    UNIQUE(session_id, turn_id)
);

-- 兼容已经存在的 V5 bff_bill；新库的 CREATE TABLE 已包含这些列。
ALTER TABLE bff_bill ADD COLUMN IF NOT EXISTS timed_out_at TIMESTAMPTZ;
ALTER TABLE bff_bill ADD COLUMN IF NOT EXISTS alert_status VARCHAR(16) NOT NULL DEFAULT 'NONE';
ALTER TABLE bff_bill ADD COLUMN IF NOT EXISTS alert_attempts INTEGER NOT NULL DEFAULT 0;
ALTER TABLE bff_bill ADD COLUMN IF NOT EXISTS alert_error TEXT;
ALTER TABLE bff_bill ADD COLUMN IF NOT EXISTS alert_next_attempt_at TIMESTAMPTZ;
ALTER TABLE bff_bill ADD COLUMN IF NOT EXISTS alert_sent_at TIMESTAMPTZ;

CREATE INDEX IF NOT EXISTS idx_bff_bill_pending
    ON bff_bill(status, next_attempt_at);
CREATE INDEX IF NOT EXISTS idx_bff_bill_alert_due
    ON bff_bill(status, alert_status, alert_next_attempt_at);
CREATE INDEX IF NOT EXISTS idx_bff_bill_account_created
    ON bff_bill(account_id, created_at DESC);

CREATE TABLE IF NOT EXISTS bff_topup (
    id TEXT PRIMARY KEY,
    account_id TEXT NOT NULL,
    amount NUMERIC(20,8) NOT NULL,
    currency TEXT NOT NULL DEFAULT 'CNY',
    status TEXT NOT NULL DEFAULT 'PENDING',
    idempotency_key TEXT NOT NULL,
    provider_ref TEXT,
    provider TEXT NOT NULL DEFAULT 'generic',
    channel TEXT,
    pay_url TEXT,
    refund_ref TEXT,
    refunded_at TIMESTAMPTZ,
    refund_attempts INTEGER NOT NULL DEFAULT 0,
    refund_next_attempt_at TIMESTAMPTZ,
    created_at TIMESTAMPTZ NOT NULL,
    paid_at TIMESTAMPTZ,
    UNIQUE(account_id, idempotency_key)
);

-- 兼容已经存在的 V5 bff_topup。
ALTER TABLE bff_topup ADD COLUMN IF NOT EXISTS provider TEXT NOT NULL DEFAULT 'generic';
ALTER TABLE bff_topup ADD COLUMN IF NOT EXISTS channel TEXT;
ALTER TABLE bff_topup ADD COLUMN IF NOT EXISTS pay_url TEXT;
ALTER TABLE bff_topup ADD COLUMN IF NOT EXISTS refund_ref TEXT;
ALTER TABLE bff_topup ADD COLUMN IF NOT EXISTS refunded_at TIMESTAMPTZ;
ALTER TABLE bff_topup ADD COLUMN IF NOT EXISTS refund_attempts INTEGER NOT NULL DEFAULT 0;
ALTER TABLE bff_topup ADD COLUMN IF NOT EXISTS refund_next_attempt_at TIMESTAMPTZ;

CREATE INDEX IF NOT EXISTS idx_bff_topup_account_created
    ON bff_topup(account_id, created_at DESC);
CREATE UNIQUE INDEX IF NOT EXISTS uq_bff_topup_refund_ref
    ON bff_topup(refund_ref) WHERE refund_ref IS NOT NULL;

CREATE TABLE IF NOT EXISTS bff_refresh_token (
    token_hash TEXT PRIMARY KEY,
    user_id TEXT NOT NULL,
    account_id TEXT NOT NULL,
    expires_at TIMESTAMPTZ NOT NULL,
    created_at TIMESTAMPTZ NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_bff_refresh_expires
    ON bff_refresh_token(expires_at);

CREATE TABLE IF NOT EXISTS bff_user (
    user_id TEXT PRIMARY KEY,
    account_id TEXT NOT NULL,
    username TEXT NOT NULL UNIQUE,
    password_hash TEXT NOT NULL,
    created_at TIMESTAMPTZ NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_bff_user_account
    ON bff_user(account_id);

CREATE TABLE IF NOT EXISTS bff_login_rate (
    bucket TEXT PRIMARY KEY,
    window_start BIGINT NOT NULL,
    count INT NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_bff_login_rate_window
    ON bff_login_rate(window_start);

CREATE TABLE IF NOT EXISTS bff_payment_event (
    provider      TEXT NOT NULL,
    event_id      TEXT NOT NULL,
    event_type    TEXT NOT NULL DEFAULT '',
    status        VARCHAR(16) NOT NULL DEFAULT 'CLAIMED',
    received_at   TIMESTAMPTZ NOT NULL DEFAULT now(),
    processed_at  TIMESTAMPTZ,
    PRIMARY KEY (provider, event_id)
);

CREATE INDEX IF NOT EXISTS idx_bff_payment_event_status
    ON bff_payment_event(status, received_at);
