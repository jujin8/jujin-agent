package com.jujin.agent.storage.object;

import com.jujin.freeway.ioc.annotation.Inject;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;

/**
 * 文件系统对象存储：{@code <home>/<bucket>/<key>}。
 *
 * <p>投喂箱使用 {@code bucket=accounts, key=<id>/inbox/<name>}，所以现有
 * {@code accounts/<id>/inbox/} 文件无需迁移即可继续读取。
 */
public final class FileObjectStorage implements ObjectStoragePort {

    private final Path root;

    @Inject
    public FileObjectStorage(@Inject("homeDir") Path home) {
        this.root = home.toAbsolutePath().normalize();
    }

    @Override
    public Optional<byte[]> get(String bucket, String key) throws IOException {
        Path file = resolve(bucket, key);
        if (!Files.isRegularFile(file)) return Optional.empty();
        return Optional.of(Files.readAllBytes(file));
    }

    @Override
    public void put(String bucket, String key, byte[] data, String contentType) throws IOException {
        Path file = resolve(bucket, key);
        Files.createDirectories(file.getParent());
        Path tmp = Files.createTempFile(file.getParent(), ".object-", ".tmp");
        try {
            Files.write(tmp, data);
            try {
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE);
            } catch (java.nio.file.AtomicMoveNotSupportedException e) {
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    @Override
    public void delete(String bucket, String key) throws IOException {
        Files.deleteIfExists(resolve(bucket, key));
    }

    @Override
    public List<ObjectInfo> list(String bucket, String prefix) throws IOException {
        String safePrefix = prefix == null ? "" : prefix;
        Path dir = root.resolve(bucket).normalize();
        if (!Files.isDirectory(dir)) return List.of();
        var out = new ArrayList<ObjectInfo>();
        try (var stream = Files.walk(dir)) {
            for (Path p : stream.filter(Files::isRegularFile).toList()) {
                String key = dir.relativize(p).toString().replace('\\', '/');
                if (!key.startsWith(safePrefix)) continue;
                out.add(new ObjectInfo(key, Files.size(p), Files.getLastModifiedTime(p).toInstant()));
            }
        }
        out.sort(Comparator.comparing(ObjectInfo::modifiedAt).reversed());
        return out;
    }

    private Path resolve(String bucket, String key) {
        if (bucket == null || !bucket.matches("[A-Za-z0-9_-]+")) {
            throw new IllegalArgumentException("bucket 非法: " + bucket);
        }
        if (key == null || key.isBlank() || key.contains("..") || key.startsWith("/")
                || key.contains("\\") || key.contains("\u0000")) {
            throw new IllegalArgumentException("object key 非法: " + key);
        }
        Path target = root.resolve(bucket).resolve(key).normalize();
        if (!target.startsWith(root.resolve(bucket))) {
            throw new IllegalArgumentException("object key 越界: " + key);
        }
        return target;
    }
}
