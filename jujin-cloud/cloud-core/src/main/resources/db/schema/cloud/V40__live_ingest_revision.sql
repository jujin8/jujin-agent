-- live ingest 原地写入的跨副本版本号：每次 append/save 递增，读侧缓存键必须带上它，
-- 否则其他副本的进程内缓存会永久停在旧数据。
ALTER TABLE cloud_data_ingest ADD COLUMN IF NOT EXISTS live_revision BIGINT NOT NULL DEFAULT 0;
