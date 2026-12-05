-- 单股时间序列读路径索引。
--
-- 回测按 (code, market, period, is_index, active ingest) 取一段连续 K 线时，
-- 主键 (code, market, period, is_index, d, ingest_id) 把 ingest_id 放在范围列 d 之后，
-- 规划器对该过滤条件估值偏高，会改走跨截面索引
-- (ingest_id, market, period, is_index, d, code)：code 落在范围列之后，
-- 一次查询退化成数百次索引重启 + filter。
--
-- 该索引把 code / ingest 放在范围列 d 之前，单股序列恢复为一次索引 seek。
-- 跨截面（按日期段预加载 snapshot / 重建）仍走 idx_cloud_bars_ingest_cross。
CREATE INDEX IF NOT EXISTS idx_cloud_bars_code_series
    ON cloud_bars (code, ingest_id, d);
