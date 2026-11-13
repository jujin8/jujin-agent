-- 决策质量/覆盖度：失败或降级的诊断可留在账本审计，但不进胜率/校准。
ALTER TABLE decision_ledger ADD COLUMN quality VARCHAR(16) NOT NULL DEFAULT 'UNKNOWN';
ALTER TABLE decision_ledger ADD COLUMN coverage INTEGER;
ALTER TABLE decision_ledger ADD COLUMN quality_reason VARCHAR(512);
CREATE INDEX IF NOT EXISTS idx_ledger_quality
    ON decision_ledger(account_id, quality, as_of);
