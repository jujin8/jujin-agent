-- 充值订单按渠道原路退款：PAID -> REFUNDING -> REFUNDED；失败回退 PAID。
ALTER TABLE bff_topup ADD COLUMN IF NOT EXISTS refund_ref TEXT;
ALTER TABLE bff_topup ADD COLUMN IF NOT EXISTS refunded_at TIMESTAMPTZ;
ALTER TABLE bff_topup ADD COLUMN IF NOT EXISTS refund_attempts INTEGER NOT NULL DEFAULT 0;
ALTER TABLE bff_topup ADD COLUMN IF NOT EXISTS refund_next_attempt_at TIMESTAMPTZ;

CREATE UNIQUE INDEX IF NOT EXISTS uq_bff_topup_refund_ref
    ON bff_topup(refund_ref) WHERE refund_ref IS NOT NULL;
