-- 对象存储兜底实现：多副本可读的二进制对象表；大对象后续可替换为 S3/OSS 适配器。
CREATE TABLE IF NOT EXISTS cloud_object (
    bucket      VARCHAR(64)  NOT NULL,
    object_key  VARCHAR(512) NOT NULL,
    content     TEXT         NOT NULL,
    content_type VARCHAR(128) DEFAULT '',
    size_bytes  BIGINT       NOT NULL,
    updated_at  TIMESTAMP    DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (bucket, object_key)
);
CREATE INDEX IF NOT EXISTS idx_cloud_object_prefix
    ON cloud_object(bucket, object_key);
