-- 组合整行 JSON 的乐观锁：双副本并发交易用 version CAS，冲突后重载重试。
ALTER TABLE cloud_portfolio
    ADD COLUMN IF NOT EXISTS version BIGINT NOT NULL DEFAULT 0;
