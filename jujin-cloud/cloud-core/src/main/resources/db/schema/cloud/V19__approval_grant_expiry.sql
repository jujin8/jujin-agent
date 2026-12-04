-- 云端审批授权必须有寿命：local 重启即清，cloud 不能变成永久授权。
ALTER TABLE cloud_approval_grant
    ADD COLUMN IF NOT EXISTS expires_at BIGINT NOT NULL DEFAULT 0;

-- 旧行按 24h 寿命补齐；已经过期的读侧会自然过滤。
UPDATE cloud_approval_grant
   SET expires_at = created_at + 86400000
 WHERE expires_at = 0;

CREATE INDEX IF NOT EXISTS idx_cloud_approval_grant_expiry
    ON cloud_approval_grant (expires_at);
