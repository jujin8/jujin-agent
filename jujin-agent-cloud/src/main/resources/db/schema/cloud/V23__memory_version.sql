-- 长期记忆整行 JSON 的乐观锁：双副本并发 remember 不互相覆盖。
ALTER TABLE cloud_memory
    ADD COLUMN IF NOT EXISTS version BIGINT NOT NULL DEFAULT 0;
