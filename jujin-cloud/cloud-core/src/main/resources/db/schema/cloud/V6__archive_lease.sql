-- 多副本归档选主：只有一个副本能拿到租约并执行归档。
CREATE TABLE IF NOT EXISTS cloud_archive_lease (
    lease_id    VARCHAR(32) PRIMARY KEY,
    owner       VARCHAR(128) NOT NULL,
    expires_at  BIGINT NOT NULL
);
