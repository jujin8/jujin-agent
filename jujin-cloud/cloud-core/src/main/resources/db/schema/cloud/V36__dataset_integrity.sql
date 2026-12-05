-- 数据集账本完整性：active 指针必须能找到对应 ingest；状态查询加索引。
ALTER TABLE cloud_data_version
    ADD CONSTRAINT fk_cloud_data_version_ingest
    FOREIGN KEY (active_ingest_id) REFERENCES cloud_data_ingest(ingest_id);

CREATE INDEX IF NOT EXISTS idx_cloud_data_ingest_status
    ON cloud_data_ingest(dataset, status);
