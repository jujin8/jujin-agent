package com.jujin.agent.cloud.store.object;

import com.jujin.agent.cloud.store.CloudDatabase;

import com.jujin.freeway.ioc.annotation.Inject;
import com.jujin.freeway.ioc.symbol.SymbolSource;

import java.io.IOException;
import java.io.InputStream;
import java.util.List;
import java.util.Optional;

/**
 * cloud 对象存储选择器：S3（配置了 endpoint/type=s3）或 PostgreSQL {@code cloud_object}。
 *
 * <p>生产不再接受本地文件卷作为对象后端；local filesystem 只属于 local 版。
 */
public final class CloudObjectStorage implements com.jujin.agent.storage.object.ObjectStoragePort {

    private final com.jujin.agent.storage.object.ObjectStoragePort delegate;
    private final long maxObjectBytes;

    @Inject
    public CloudObjectStorage(CloudDatabase database, SymbolSource symbols) {
        this.maxObjectBytes = parsePositive(symbols.resolve("agent.object.max-bytes", "8388608"),
            PostgresObjectStorage.DEFAULT_MAX_OBJECT_BYTES);
        String type = symbols.resolve("agent.object.type", "").strip();
        String s3Endpoint = symbols.resolve("agent.object.s3.endpoint", "").strip();
        if ("s3".equalsIgnoreCase(type) || !s3Endpoint.isEmpty()) {
            this.delegate = S3ObjectStorage.fromSymbols(symbols);
        } else {
            this.delegate = new PostgresObjectStorage(database, maxObjectBytes);
        }
    }

    public String backend() {
        return delegate instanceof S3ObjectStorage ? "s3" : "postgres";
    }

    public long maxObjectBytes() {
        return maxObjectBytes;
    }

    @Override public Optional<byte[]> get(String bucket, String key) throws IOException {
        return delegate.get(bucket, key);
    }

    @Override public void put(String bucket, String key, byte[] data, String contentType)
            throws IOException {
        delegate.put(bucket, key, data, contentType);
    }

    @Override public void delete(String bucket, String key) throws IOException {
        delegate.delete(bucket, key);
    }

    @Override public List<ObjectInfo> list(String bucket, String prefix) throws IOException {
        return delegate.list(bucket, prefix);
    }

    @Override public List<ObjectInfo> list(String bucket, String prefix, int limit, int offset)
            throws IOException {
        return delegate.list(bucket, prefix, limit, offset);
    }

    @Override public Optional<InputStream> getStream(String bucket, String key) throws IOException {
        return delegate.getStream(bucket, key);
    }

    @Override public void putStream(String bucket, String key, InputStream data, long size,
                                    String contentType) throws IOException {
        delegate.putStream(bucket, key, data, size, contentType);
    }

    private static long parsePositive(String raw, long fallback) {
        try {
            long value = Long.parseLong(raw == null ? "" : raw.strip());
            return value > 0 ? value : fallback;
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

}
