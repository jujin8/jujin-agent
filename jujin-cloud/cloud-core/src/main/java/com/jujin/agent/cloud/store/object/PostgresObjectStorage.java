package com.jujin.agent.cloud.store.object;

import com.jujin.agent.cloud.store.CloudDatabase;

import com.jujin.agent.storage.object.ObjectStoragePort;
import com.jujin.freeway.db.Row;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * cloud 对象存储：共享 Postgres 的 {@code cloud_object} 表。
 *
 * <p>当前实现把字节放在 PG，保证多副本可读；接口与 S3/OSS 适配器一致，
 * 后续替换实现不需要改 Inbox/报告/文档调用方。
 */
public final class PostgresObjectStorage implements ObjectStoragePort {

    /** 报告/JSON/正文场景的单对象默认上限：8 MiB。 */
    public static final long DEFAULT_MAX_OBJECT_BYTES = 8L * 1024 * 1024;

    private final CloudDatabase database;
    private final long maxObjectBytes;

    public PostgresObjectStorage(CloudDatabase database) {
        this(database, DEFAULT_MAX_OBJECT_BYTES);
    }

    public PostgresObjectStorage(CloudDatabase database, long maxObjectBytes) {
        this.database = database;
        this.maxObjectBytes = maxObjectBytes <= 0 ? Long.MAX_VALUE : maxObjectBytes;
    }

    public long maxObjectBytes() {
        return maxObjectBytes;
    }

    @Override
    public Optional<byte[]> get(String bucket, String key) throws IOException {
        require(bucket, key);
        try {
            return database.db().query("SELECT content FROM cloud_object "
                    + "WHERE bucket = ? AND object_key = ?", bucket, key)
                .one(Row.class)
                .map(r -> r.asBytes("content"));
        } catch (RuntimeException e) {
            throw new IOException("读取对象失败: " + bucket + "/" + key, e);
        }
    }

    @Override
    public void put(String bucket, String key, byte[] data, String contentType) throws IOException {
        require(bucket, key);
        if (data == null) throw new IOException("对象内容为空");
        if (data.length > maxObjectBytes) {
            throw new IOException("对象过大：" + data.length + " 字节（上限 "
                + maxObjectBytes + "）: " + bucket + "/" + key);
        }
        try {
            database.db().execute("""
                INSERT INTO cloud_object(bucket, object_key, content, content_type, size_bytes)
                VALUES (?, ?, ?, ?, ?)
                ON CONFLICT (bucket, object_key)
                DO UPDATE SET content = EXCLUDED.content,
                    content_type = EXCLUDED.content_type,
                    size_bytes = EXCLUDED.size_bytes,
                    updated_at = CURRENT_TIMESTAMP
                """, bucket, key, data,
                contentType == null ? "" : contentType, data.length);
        } catch (RuntimeException e) {
            throw new IOException("写入对象失败: " + bucket + "/" + key, e);
        }
    }

    @Override
    public void putStream(String bucket, String key, java.io.InputStream data, long sizeHint,
                          String contentType) throws IOException {
        if (data == null) throw new IOException("对象内容为空");
        if (sizeHint > maxObjectBytes) {
            throw new IOException("对象过大：" + sizeHint + " 字节（上限 "
                + maxObjectBytes + "）: " + bucket + "/" + key);
        }
        var out = new java.io.ByteArrayOutputStream(
            sizeHint > 0 && sizeHint < Integer.MAX_VALUE ? (int) sizeHint : 8192);
        byte[] buffer = new byte[8192];
        int n;
        long total = 0;
        while ((n = data.read(buffer)) >= 0) {
            total += n;
            if (total > maxObjectBytes) {
                throw new IOException("对象过大：超过上限 " + maxObjectBytes + ": "
                    + bucket + "/" + key);
            }
            out.write(buffer, 0, n);
        }
        put(bucket, key, out.toByteArray(), contentType);
    }

    /** 导入/回填时避免把已有新对象覆盖成旧文件。 */
    public boolean exists(String bucket, String key) throws IOException {
        require(bucket, key);
        try {
            return database.db().query("SELECT 1 AS present FROM cloud_object "
                    + "WHERE bucket = ? AND object_key = ?", bucket, key)
                .one(Row.class).isPresent();
        } catch (RuntimeException e) {
            throw new IOException("检查对象失败: " + bucket + "/" + key, e);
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
        return list(bucket, prefix, Integer.MAX_VALUE, 0);
    }

    @Override
    public List<ObjectInfo> list(String bucket, String prefix, int limit, int offset)
            throws IOException {
        if (bucket == null || bucket.isBlank()) throw new IOException("bucket 为空");
        String p = prefix == null ? "" : prefix;
        int max = limit <= 0 ? ObjectStoragePort.DEFAULT_LIST_LIMIT : limit;
        try {
            String escaped = p.replace("\\", "\\\\")
                .replace("%", "\\%").replace("_", "\\_");
            List<Row> rows = database.db().query("SELECT object_key, size_bytes, updated_at "
                    + "FROM cloud_object WHERE bucket = ? AND object_key LIKE ? ESCAPE '\\' "
                    + "ORDER BY object_key LIMIT ? OFFSET ?",
                bucket, escaped + "%", max, Math.max(0, offset)).list(Row.class);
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
