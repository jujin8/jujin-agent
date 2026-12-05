package com.jujin.agent.cloud.store;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;

/**
 * 一次性把旧 {@code <root>/<bucket>/<key>} 文件对象导入 PostgreSQL。
 * 默认跳过目标已存在的 key，避免旧文件覆盖较新的数据库对象。
 */
public final class CloudObjectFileImporter {

    public record Report(int scanned, int imported, int skipped, int failed, long bytes,
                         List<String> errors) {}

    private final Path root;
    private final PostgresObjectStorage target;
    private final boolean overwrite;
    private final boolean dryRun;
    private final long maxBytes;

    public CloudObjectFileImporter(Path root, PostgresObjectStorage target,
                                   boolean overwrite, boolean dryRun, long maxBytes) {
        this.root = root.toAbsolutePath().normalize();
        this.target = target;
        this.overwrite = overwrite;
        this.dryRun = dryRun;
        this.maxBytes = maxBytes <= 0 ? PostgresObjectStorage.DEFAULT_MAX_OBJECT_BYTES : maxBytes;
    }

    public Report run() throws IOException {
        if (!Files.isDirectory(root)) {
            throw new IOException("文件对象根目录不存在: " + root);
        }
        int scanned = 0, imported = 0, skipped = 0, failed = 0;
        long bytes = 0;
        List<String> errors = new ArrayList<>();
        try (var buckets = Files.list(root)) {
            for (Path bucketDir : buckets.filter(Files::isDirectory).toList()) {
                String bucket = bucketDir.getFileName().toString();
                if (bucket.startsWith(".")) continue;
                if (!bucket.matches("[A-Za-z0-9_-]+")) {
                    failed++;
                    addError(errors, "非法 bucket: " + bucket);
                    continue;
                }
                try (var files = Files.walk(bucketDir)) {
                    for (Path file : files.filter(Files::isRegularFile).toList()) {
                        if (file.getFileName().toString().endsWith(".tmp")) continue;
                        scanned++;
                        String key = bucketDir.relativize(file).toString().replace('\\', '/');
                        try {
                            long size = Files.size(file);
                            if (size > maxBytes) {
                                failed++;
                                addError(errors, "对象过大: " + bucket + "/" + key
                                    + " (" + size + " > " + maxBytes + ")");
                                continue;
                            }
                            if (!overwrite && target.exists(bucket, key)) {
                                skipped++;
                                continue;
                            }
                            byte[] data = Files.readAllBytes(file);
                            String contentType = verifyAndContentType(bucket, key, data);
                            if (!dryRun) target.put(bucket, key, data, contentType);
                            imported++;
                            bytes += data.length;
                        } catch (IOException | RuntimeException e) {
                            failed++;
                            addError(errors, bucket + "/" + key + ": " + e.getMessage());
                        }
                    }
                }
            }
        }
        return new Report(scanned, imported, skipped, failed, bytes, List.copyOf(errors));
    }

    /** 读旧 .meta（sha256\\tsize\\tcontentType），有校验和就验证；缺失时按历史对象兼容。 */
    private String verifyAndContentType(String bucket, String key, byte[] data) throws IOException {
        Path meta = root.resolve(".meta").resolve(bucket).resolve(key + ".meta").normalize();
        if (!meta.startsWith(root.resolve(".meta"))) throw new IOException("meta 路径越界");
        if (!Files.isRegularFile(meta)) return "application/octet-stream";
        String line = Files.readString(meta).strip();
        String[] parts = line.split("\\t", -1);
        if (parts.length >= 1 && !parts[0].isBlank()) {
            String actual = HexFormat.of().formatHex(sha256(data));
            if (!parts[0].equalsIgnoreCase(actual)) {
                throw new IOException("SHA-256 校验失败（文件可能损坏）");
            }
        }
        return parts.length >= 3 && !parts[2].isBlank() ? parts[2] : "application/octet-stream";
    }

    private static byte[] sha256(byte[] data) throws IOException {
        try {
            return MessageDigest.getInstance("SHA-256").digest(data);
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IOException("当前 JVM 不支持 SHA-256", e);
        }
    }

    private static void addError(List<String> errors, String message) {
        if (errors.size() < 20) errors.add(message);
    }
}
