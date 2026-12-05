CREATE INDEX IF NOT EXISTS idx_bff_wallet_tx_account_created
    ON bff_wallet_tx(account_id, created_at DESC);

CREATE INDEX IF NOT EXISTS idx_bff_bill_account_created
    ON bff_bill(account_id, created_at DESC);

CREATE INDEX IF NOT EXISTS idx_bff_topup_account_created
    ON bff_topup(account_id, created_at DESC);

CREATE INDEX IF NOT EXISTS idx_bff_refresh_expires
    ON bff_refresh_token(expires_at);

CREATE INDEX IF NOT EXISTS idx_bff_user_account
    ON bff_user(account_id);
