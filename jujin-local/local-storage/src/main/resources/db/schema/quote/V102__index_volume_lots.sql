-- V102：指数 K 线成交量「股 → 手」，并清掉指数伪造成交额（一次性迁移）。
--
-- 背景：
--   * 本地 bars 的成交量统一为「手」（V100 注释写“股”已过时，但 V100 已被账本
--     记录 checksum，不能改；以本文件为准）。
--   * 腾讯指数 K 线的 volume 字段是市场成交量（股），而个股是手。旧采集把它
--     原样写入 is_index=1，导致指数行大 100 倍。
--   * 指数 OHLC 是指数点位，不是成交价；旧代码用“点位 × 成交量”估算的指数
--     amt 没有金融意义，这里一并置 0。指数成交额由行情快照/简报提供。
--
-- 只影响 is_index=1；个股行已经是手/万元，不动。
-- 自证标记 volume_unit=lot 与 UPDATE 在同一迁移事务里生效。
UPDATE bars SET v = v / 100 WHERE is_index = 1 AND v >= 100;
UPDATE bars SET amt = 0 WHERE is_index = 1;

INSERT INTO app_meta (k, v) VALUES ('volume_unit', 'lot')
ON CONFLICT(k) DO UPDATE SET v = excluded.v;
