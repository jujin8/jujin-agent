-- 对象冷归档：旧对象先复制到 archive，再从 live 表清理；归档本身可按更长保留期清理。
CREATE TABLE IF NOT EXISTS cloud_object_archive (
    bucket       VARCHAR(64)  NOT NULL,
    object_key   VARCHAR(512) NOT NULL,
    content      BYTEA        NOT NULL,
    content_type VARCHAR(128) DEFAULT '',
    size_bytes   BIGINT       NOT NULL,
    updated_at   TIMESTAMP    NOT NULL,
    archived_at  TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (bucket, object_key, archived_at),
    UNIQUE (bucket, object_key, updated_at)
);

CREATE INDEX IF NOT EXISTS idx_cloud_object_archive_archived_at
    ON cloud_object_archive(archived_at);
