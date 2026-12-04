package com.jujin.agent.cloud.store;

import com.jujin.agent.storage.object.FileObjectStorage;
import com.jujin.agent.storage.object.ObjectStoragePort;
import com.jujin.freeway.ioc.annotation.Inject;
import com.jujin.freeway.ioc.symbol.SymbolSource;

import java.io.IOException;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.List;
import java.util.Optional;

/**
 * cloud 对象存储选择器。
 *
 * <pre>
 * agent.object.root=/mnt/jujin/objects
 * </pre>
 *
 * 配置了共享持久卷时使用 {@link FileObjectStorage}（适合作为无 S3 时限的长期方案）；
 * 未配置时回落到 PostgreSQL {@code cloud_object}（多副本无共享卷时的安全兜底）。
 *
 * <p>共享卷必须是所有 API/Worker 副本共同可见的持久化卷，不能用容器临时盘。
 */
public final class CloudObjectStorage implements ObjectStoragePort {

    private static final java.util.List<String> KNOWN_BUCKETS = java.util.List.of(
        "accounts", "runs", "backtest-results", "batch-scores");

    private final ObjectStoragePort delegate;

    @Inject
    public CloudObjectStorage(CloudDatabase database, SymbolSource symbols,
                              @Inject("dataDir") Path dataDir) {
        String type = symbols.resolve("agent.object.type", "").strip();
        String s3Endpoint = symbols.resolve("agent.object.s3.endpoint", "").strip();
        if ("s3".equalsIgnoreCase(type) || !s3Endpoint.isEmpty()) {
            this.delegate = S3ObjectStorage.fromSymbols(symbols);
        } else {
            String configured = symbols.resolve("agent.object.root", "");
            if (configured == null) configured = "";
            configured = configured.strip();
            if (!configured.isEmpty()) {
                long maxBytes = parseMaxBytes(symbols.resolve("agent.object.max-bytes", "0"));
                long maxBucketBytes = parseMaxBytes(
                    symbols.resolve("agent.object.max-bucket-bytes", "0"));
                Map<String, Long> bucketLimits = new LinkedHashMap<>();
                for (String bucket : KNOWN_BUCKETS) {
                    long limit = parseMaxBytes(symbols.resolve(
                        "agent.object.max-bucket-bytes." + bucket, "0"));
                    if (limit > 0) bucketLimits.put(bucket, limit);
                }
                this.delegate = FileObjectStorage.at(Path.of(configured), maxBytes,
                    maxBucketBytes, bucketLimits);
            } else {
                this.delegate = new PostgresObjectStorage(database);
            }
        }
    }

    public boolean usingFilesystem() {
        return delegate instanceof FileObjectStorage;
    }

    public String backend() {
        if (usingFilesystem()) return "filesystem";
        if (delegate instanceof S3ObjectStorage) return "s3";
        return "postgres";
    }

    /** 文件模式全量审计；Postgres 模式返回 empty。 */
    public Optional<FileObjectStorage.AuditResult> auditFiles() throws IOException {
        if (delegate instanceof FileObjectStorage files) return Optional.of(files.audit());
        return Optional.empty();
    }

    public long maxBucketBytes() {
        return delegate instanceof FileObjectStorage files ? files.maxBucketBytes() : 0;
    }

    public long bucketLimitBytes(String bucket) {
        return delegate instanceof FileObjectStorage files ? files.bucketLimitBytes(bucket) : 0;
    }

    public java.util.List<FileObjectStorage.TrashItem> listTrash() throws IOException {
        if (delegate instanceof FileObjectStorage files) return files.listTrash();
        return java.util.List.of();
    }

    public boolean restore(String bucket, String key, String id) throws IOException {
        if (delegate instanceof FileObjectStorage files) return files.restore(bucket, key, id);
        return false;
    }

    public int purgeTrash(java.time.Instant cutoff) throws IOException {
        if (delegate instanceof FileObjectStorage files) return files.purgeTrash(cutoff);
        return 0;
    }

    private static long parseMaxBytes(String raw) {
        try { return Long.parseLong(raw == null ? "0" : raw.strip()); }
        catch (NumberFormatException e) { return 0; }
    }

    @Override public Optional<byte[]> get(String bucket, String key) throws IOException {
        return delegate.get(bucket, key);
    }
    @Override public void put(String bucket, String key, byte[] data, String contentType) throws IOException {
        delegate.put(bucket, key, data, contentType);
    }
    @Override public void delete(String bucket, String key) throws IOException {
        delegate.delete(bucket, key);
    }
    @Override public List<ObjectInfo> list(String bucket, String prefix) throws IOException {
        return delegate.list(bucket, prefix);
    }
    @Override public Optional<java.io.InputStream> getStream(String bucket, String key)
            throws IOException {
        return delegate.getStream(bucket, key);
    }
    @Override public void putStream(String bucket, String key, java.io.InputStream data,
                                    long sizeHint, String contentType) throws IOException {
        delegate.putStream(bucket, key, data, sizeHint, contentType);
    }
}
