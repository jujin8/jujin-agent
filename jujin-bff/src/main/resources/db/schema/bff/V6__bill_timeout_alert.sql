-- 账单超时告警：TIMEOUT 账单由维护器投递；告警是旁路，不阻塞扣费/对账。
ALTER TABLE bff_bill ADD COLUMN IF NOT EXISTS timed_out_at TIMESTAMPTZ;
ALTER TABLE bff_bill ADD COLUMN IF NOT EXISTS alert_status VARCHAR(16) NOT NULL DEFAULT 'NONE';
ALTER TABLE bff_bill ADD COLUMN IF NOT EXISTS alert_attempts INTEGER NOT NULL DEFAULT 0;
ALTER TABLE bff_bill ADD COLUMN IF NOT EXISTS alert_error TEXT;
ALTER TABLE bff_bill ADD COLUMN IF NOT EXISTS alert_next_attempt_at TIMESTAMPTZ;
ALTER TABLE bff_bill ADD COLUMN IF NOT EXISTS alert_sent_at TIMESTAMPTZ;

CREATE INDEX IF NOT EXISTS idx_bff_bill_alert_due
    ON bff_bill(status, alert_status, alert_next_attempt_at);
