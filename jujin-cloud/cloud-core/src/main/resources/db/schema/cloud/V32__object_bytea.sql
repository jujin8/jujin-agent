-- 对象存储兜底从 base64 TEXT 改为原生 BYTEA，避免 33% 膨胀和编解码开销。
ALTER TABLE cloud_object
    ALTER COLUMN content TYPE BYTEA
    USING decode(content, 'base64');
