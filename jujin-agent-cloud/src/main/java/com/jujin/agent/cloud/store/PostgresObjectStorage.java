package com.jujin.agent.cloud.store;

import com.jujin.agent.storage.object.ObjectStoragePort;
import com.jujin.freeway.db.Row;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Optional;

/**
 * cloud 对象存储：共享 Postgres 的 {@code cloud_object} 表。
 *
 * <p>当前实现把字节放在 PG，保证多副本可读；接口与 S3/OSS 适配器一致，
 * 后续替换实现不需要改 Inbox/报告/文档调用方。
 */
public final class PostgresObjectStorage implements ObjectStoragePort {

    private final CloudDatabase database;

    public PostgresObjectStorage(CloudDatabase database) {
        this.database = database;
    }

    @Override
    public Optional<byte[]> get(String bucket, String key) throws IOException {
        require(bucket, key);
        try {
            return database.db().query("SELECT content FROM cloud_object "
                    + "WHERE bucket = ? AND object_key = ?", bucket, key)
                .one(String.class)
                .map(Base64.getDecoder()::decode);
        } catch (RuntimeException e) {
            throw new IOException("读取对象失败: " + bucket + "/" + key, e);
        }
    }

    @Override
    public void put(String bucket, String key, byte[] data, String contentType) throws IOException {
        require(bucket, key);
        try {
            database.db().execute("""
                INSERT INTO cloud_object(bucket, object_key, content, content_type, size_bytes)
                VALUES (?, ?, ?, ?, ?)
                ON CONFLICT (bucket, object_key)
                DO UPDATE SET content = EXCLUDED.content,
                    content_type = EXCLUDED.content_type,
                    size_bytes = EXCLUDED.size_bytes,
                    updated_at = CURRENT_TIMESTAMP
                """, bucket, key, Base64.getEncoder().encodeToString(data),
                contentType == null ? "" : contentType, data.length);
        } catch (RuntimeException e) {
            throw new IOException("写入对象失败: " + bucket + "/" + key, e);
        }
    }

    @Override
    public void delete(String bucket, String key) throws IOException {
        require(bucket, key);
        try {
            database.db().execute("DELETE FROM cloud_object WHERE bucket = ? AND object_key = ?",
                bucket, key);
        } catch (RuntimeException e) {
            throw new IOException("删除对象失败: " + bucket + "/" + key, e);
        }
    }

    @Override
    public List<ObjectInfo> list(String bucket, String prefix) throws IOException {
        if (bucket == null || bucket.isBlank()) throw new IOException("bucket 为空");
        String p = prefix == null ? "" : prefix;
        try {
            List<Row> rows = database.db().query("SELECT object_key, size_bytes, updated_at "
                    + "FROM cloud_object WHERE bucket = ? AND object_key LIKE ? ORDER BY object_key",
                bucket, p + "%").list(Row.class);
            List<ObjectInfo> out = new ArrayList<>();
            for (Row r : rows) {
                out.add(new ObjectInfo(r.asString("object_key"), r.asLong("size_bytes"),
                    r.asInstant("updated_at")));
            }
            return out;
        } catch (RuntimeException e) {
            throw new IOException("列举对象失败: " + bucket + "/" + p, e);
        }
    }

    private static void require(String bucket, String key) throws IOException {
        if (bucket == null || bucket.isBlank() || key == null || key.isBlank()) {
            throw new IOException("bucket/key 不能为空");
        }
    }
}
