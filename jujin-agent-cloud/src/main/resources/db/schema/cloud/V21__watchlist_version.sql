-- 自选列表整行 JSON + 版本号：双副本并发读改写用 CAS，避免后写覆盖前写。
ALTER TABLE cloud_watchlist
    ADD COLUMN IF NOT EXISTS version BIGINT NOT NULL DEFAULT 0;
