-- 充值订单接入微信/支付宝等真实支付渠道；generic 仍由签名回调推进。
ALTER TABLE bff_topup ADD COLUMN IF NOT EXISTS provider TEXT NOT NULL DEFAULT 'generic';
ALTER TABLE bff_topup ADD COLUMN IF NOT EXISTS channel TEXT;
ALTER TABLE bff_topup ADD COLUMN IF NOT EXISTS pay_url TEXT;
