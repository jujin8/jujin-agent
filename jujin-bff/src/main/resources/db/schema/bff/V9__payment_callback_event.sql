-- 支付/退款回调幂等账本：同 provider + event_id 只处理一次。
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
