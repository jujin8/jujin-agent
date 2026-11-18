-- 画像整行 JSON 的乐观锁：并发 PUT 不静默覆盖。
ALTER TABLE cloud_user_profile
    ADD COLUMN IF NOT EXISTS version BIGINT NOT NULL DEFAULT 0;
