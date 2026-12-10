-- V39：cloud_bars 指数成交量「股 → 手」，并清掉指数伪造成交额。
--
-- 与 local quote.db 的 V102 同口径：
--   * cloud_bars.v 对个股是手；指数行此前沿用了腾讯源的市场成交量（股）。
--   * 指数 OHLC 是指数点位，amt 的“点位 × 成交量”没有金融意义。
--
-- 旧 cloud 数据来自 local quote.db 全量导入，因此这里对所有 ingest 行做一次性
-- 口径修正；之后新导入由 QuoteSqliteImporter 按源库 app_meta.volume_unit 归一。
-- 用 cloud_data_meta 记录自证标记，避免只信迁移账本。
CREATE TABLE IF NOT EXISTS cloud_data_meta (
    k          TEXT PRIMARY KEY,
    v          TEXT NOT NULL,
    updated_at BIGINT NOT NULL
);

UPDATE cloud_bars SET v = v / 100 WHERE is_index = 1 AND v >= 100;
UPDATE cloud_bars SET amt = 0 WHERE is_index = 1;

INSERT INTO cloud_data_meta (k, v, updated_at)
VALUES ('volume_unit', 'lot', (EXTRACT(EPOCH FROM clock_timestamp()) * 1000)::BIGINT)
ON CONFLICT (k) DO UPDATE SET v = EXCLUDED.v, updated_at = EXCLUDED.updated_at;
