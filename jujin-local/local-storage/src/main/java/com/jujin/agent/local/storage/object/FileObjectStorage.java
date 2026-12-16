package com.jujin.agent.local.storage.object;

import com.jujin.agent.storage.object.ObjectStoragePort;

import com.jujin.freeway.ioc.annotation.Inject;
import com.jujin.freeway.ioc.symbol.SymbolSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 文件系统对象存储：{@code <root>/<bucket>/<key>}。
 *
 * <p>长期本地/共享卷模式：根目录应放在持久化磁盘或 NFS/云盘挂载点，而不是
 * 临时盘。写入使用临时文件 + fsync + 原子 move；每个对象旁在隐藏的
 * {@code <root>/.meta/} 下保存 SHA-256 元数据，读取时校验，发现磁盘损坏不会
 * 静默返回坏内容。
 *
 * <p>兼容原先 {@code <home>/<bucket>/<key>} 布局：投喂箱
 * {@code bucket=accounts, key=<id>/inbox/<name>} 无需迁移。
 */
public final class FileObjectStorage implements ObjectStoragePort {

    private static final Logger LOG = LoggerFactory.getLogger(FileObjectStorage.class);
    private static final String META_DIR = ".meta";
    private static final String TRASH_DIR = ".trash";
    private static final String META_SUFFIX = ".meta";
    /** 与项目内对象存储调用方使用的 bucket 集合对齐（SymbolSource 无前缀枚举能力，显式列已知项）。 */
    private static final List<String> KNOWN_BUCKETS = List.of(
        "accounts", "runs", "recommendations", "batch-scores", "backtest-results", "event-backfill");
    /** 进程内读写隔离：写方原子替换对象+.meta 时读方不能看到中间态；跨进程仍为 best-effort。 */
    private final java.util.concurrent.locks.ReentrantReadWriteLock ioLock =
        new java.util.concurrent.locks.ReentrantReadWriteLock();
    private final java.util.concurrent.locks.Lock writeLock = ioLock.writeLock();
    private final java.util.concurrent.locks.Lock readLock = ioLock.readLock();

    private final Path root;
    private final long maxObjectBytes;
    private final long maxBucketBytes;
    private final Map<String, Long> bucketLimits;

    /** 生产注入：读取 agent.object.* 配额配置，避免文档配置了却从不生效。 */
    @Inject
    public FileObjectStorage(@Inject("homeDir") Path home, SymbolSource symbols) {
        this(home, true,
            symbols == null ? 0 : parseLimit(symbols.resolve("agent.object.max-bytes", "")),
            symbols == null ? 0 : parseLimit(symbols.resolve("agent.object.max-bucket-bytes", "")),
            symbols == null ? Map.of() : parseBucketLimits(symbols));
    }

    /** 测试/无配置构造：不限额。 */
    public FileObjectStorage(Path home) {
        this(home, true, Long.MAX_VALUE, 0);
    }

    private static long parseLimit(String raw) {
        if (raw == null || raw.isBlank()) return 0;
        try {
            return Math.max(0, Long.parseLong(raw.strip()));
        } catch (NumberFormatException e) {
            LOG.warn("忽略非法对象存储配额值: {}", raw);
            return 0;
        }
    }

    private static Map<String, Long> parseBucketLimits(SymbolSource symbols) {
        var out = new java.util.LinkedHashMap<String, Long>();
        for (String bucket : KNOWN_BUCKETS) {
            long limit = parseLimit(symbols.resolve("agent.object.max-bucket-bytes." + bucket, ""));
            if (limit > 0) out.put(bucket, limit);
        }
        return out;
    }

    /** 显式根目录：cloud 共享持久卷 / 测试。 */
    public FileObjectStorage(Path root, boolean explicitRoot) {
        this(root, explicitRoot, Long.MAX_VALUE, 0);
    }

    public FileObjectStorage(Path root, boolean explicitRoot, long maxObjectBytes) {
        this(root, explicitRoot, maxObjectBytes, 0);
    }

    public FileObjectStorage(Path root, boolean explicitRoot, long maxObjectBytes,
                             long maxBucketBytes) {
        this(root, explicitRoot, maxObjectBytes, maxBucketBytes, Map.of());
    }

    public FileObjectStorage(Path root, boolean explicitRoot, long maxObjectBytes,
                             long maxBucketBytes, Map<String, Long> bucketLimits) {
        this.root = root.toAbsolutePath().normalize();
        this.maxObjectBytes = maxObjectBytes <= 0 ? Long.MAX_VALUE : maxObjectBytes;
        this.maxBucketBytes = maxBucketBytes <= 0 ? 0 : maxBucketBytes;
        this.bucketLimits = bucketLimits == null ? Map.of() : Map.copyOf(bucketLimits);
    }

    public static FileObjectStorage at(Path root) {
        return new FileObjectStorage(root, true);
    }

    public static FileObjectStorage at(Path root, long maxObjectBytes) {
        return new FileObjectStorage(root, true, maxObjectBytes);
    }

    public static FileObjectStorage at(Path root, long maxObjectBytes, long maxBucketBytes) {
        return new FileObjectStorage(root, true, maxObjectBytes, maxBucketBytes);
    }

    public static FileObjectStorage at(Path root, long maxObjectBytes, long maxBucketBytes,
                                       Map<String, Long> bucketLimits) {
        return new FileObjectStorage(root, true, maxObjectBytes, maxBucketBytes, bucketLimits);
    }

    public long maxBucketBytes() { return maxBucketBytes; }

    /** 该 bucket 生效的上限：独立配置优先，否则全局兜底。 */
    public long bucketLimitBytes(String bucket) {
        long perBucket = bucketLimits.getOrDefault(bucket, 0L);
        return perBucket > 0 ? perBucket : maxBucketBytes;
    }

    /** 当前 bucket 的活跃对象字节数（不含 .trash/.meta）。 */
    public long bucketBytes(String bucket) throws IOException {
        Path dir = resolveBucket(bucket);
        if (!Files.isDirectory(dir)) return 0;
        long total = 0;
        try (var files = Files.walk(dir)) {
            for (Path p : files.filter(Files::isRegularFile).toList()) {
                if (p.getFileName().toString().endsWith(".tmp")) continue;
                total += Files.size(p);
            }
        }
        return total;
    }

    @Override
    public Optional<byte[]> get(String bucket, String key) throws IOException {
        readLock.lock();
        try {
            Path file = resolve(bucket, key);
            if (!Files.isRegularFile(file)) return Optional.empty();
            byte[] data = Files.readAllBytes(file);
            verifyChecksum(bucket, key, data);
            return Optional.of(data);
        } finally {
            readLock.unlock();
        }
    }

    @Override
    public Optional<InputStream> getStream(String bucket, String key) throws IOException {
        readLock.lock();
        try {
            Path file = resolve(bucket, key);
            if (!Files.isRegularFile(file)) return Optional.empty();
            // 流式读取不在打开时做全文件 digest；完整性审计仍由 audit()/checksum() 负责。
            return Optional.of(Files.newInputStream(file));
        } finally {
            readLock.unlock();
        }
    }

    @Override
    public void put(String bucket, String key, byte[] data, String contentType) throws IOException {
        if (data == null) throw new IOException("对象内容为空");
        if (data.length > maxObjectBytes) {
            throw new IOException("对象过大：" + data.length + " 字节（上限 " + maxObjectBytes + "）");
        }
        writeLock.lock();
        try {
            Path file = resolve(bucket, key);
            long bucketLimit = bucketLimitBytes(bucket);
            long current = bucketBytesExcluding(bucket, file);
            if (bucketLimit > 0 && current + data.length > bucketLimit) {
                throw new IOException("bucket 容量超限：" + (current + data.length)
                    + " 字节（上限 " + bucketLimit + "）");
            }
            Files.createDirectories(file.getParent());
            Path tmp = Files.createTempFile(file.getParent(), ".object-", ".tmp");
            Path tmpMeta = null;
            try {
                try (FileChannel ch = FileChannel.open(tmp, StandardOpenOption.WRITE,
                        StandardOpenOption.TRUNCATE_EXISTING)) {
                    ByteBuffer buffer = ByteBuffer.wrap(data);
                    while (buffer.hasRemaining()) ch.write(buffer);
                    ch.force(true);
                }
                tmpMeta = writeMetaTemp(bucket, key, sha256(data), data.length, contentType);
                installWithMeta(tmp, tmpMeta, file, metaPath(bucket, key));
            } finally {
                Files.deleteIfExists(tmp);
                if (tmpMeta != null) Files.deleteIfExists(tmpMeta);
            }
        } finally {
            writeLock.unlock();
        }
    }

    @Override
    public void putStream(String bucket, String key, InputStream data, long sizeHint,
                          String contentType) throws IOException {
        if (data == null) throw new IOException("对象内容为空");
        if (sizeHint > maxObjectBytes) {
            throw new IOException("对象过大：" + sizeHint + " 字节（上限 " + maxObjectBytes + "）");
        }
        writeLock.lock();
        try {
            Path file = resolve(bucket, key);
            long bucketLimit = bucketLimitBytes(bucket);
            long current = bucketBytesExcluding(bucket, file);
            if (bucketLimit > 0 && sizeHint > 0 && current + sizeHint > bucketLimit) {
                throw new IOException("bucket 容量超限：" + (current + sizeHint)
                    + " 字节（上限 " + bucketLimit + "）");
            }
            Files.createDirectories(file.getParent());
            Path tmp = Files.createTempFile(file.getParent(), ".object-", ".tmp");
            Path tmpMeta = null;
            long total = 0;
            try {
                MessageDigest digest;
                try { digest = MessageDigest.getInstance("SHA-256"); }
                catch (java.security.NoSuchAlgorithmException e) {
                    throw new IOException("当前 JVM 不支持 SHA-256", e);
                }
                try (OutputStream raw = Files.newOutputStream(tmp, StandardOpenOption.TRUNCATE_EXISTING);
                     var out = new DigestOutputStream(raw, digest)) {
                    byte[] buffer = new byte[8192];
                    int n;
                    while ((n = data.read(buffer)) >= 0) {
                        total += n;
                        if (total > maxObjectBytes) {
                            throw new IOException("对象过大：超过上限 " + maxObjectBytes);
                        }
                        if (bucketLimit > 0 && current + total > bucketLimit) {
                            throw new IOException("bucket 容量超限：超过上限 " + bucketLimit);
                        }
                        out.write(buffer, 0, n);
                    }
                    out.flush();
                }
                tmpMeta = writeMetaTemp(bucket, key, HexFormat.of().formatHex(digest.digest()),
                    total, contentType);
                installWithMeta(tmp, tmpMeta, file, metaPath(bucket, key));
            } finally {
                Files.deleteIfExists(tmp);
                if (tmpMeta != null) Files.deleteIfExists(tmpMeta);
            }
        } finally {
            writeLock.unlock();
        }
    }

    @Override
    public void delete(String bucket, String key) throws IOException {
        writeLock.lock();
        try {
            Path object = resolve(bucket, key);
            if (!Files.isRegularFile(object)) return;
            String stamp = System.currentTimeMillis() + "-" + java.util.UUID.randomUUID();
            Path trash = root.resolve(TRASH_DIR).resolve(bucket).resolve(key)
                .resolve(stamp + ".obj");
            Files.createDirectories(trash.getParent());
            move(object, trash);
            Path meta = metaPath(bucket, key);
            if (Files.isRegularFile(meta)) {
                try {
                    move(meta, trash.resolveSibling(trash.getFileName() + ".meta"));
                } catch (IOException | RuntimeException e) {
                    try { move(trash, object); } catch (IOException ignored) { }
                    throw e;
                }
            }
        } finally {
            writeLock.unlock();
        }
    }

    /** 回收站条目。 */
    public record TrashItem(String bucket, String key, String id, long bytes,
                            java.time.Instant deletedAt) {}

    /** 列出回收站对象（默认只列对象文件，不列 .meta）。 */
    public List<TrashItem> listTrash() throws IOException {
        Path trashRoot = root.resolve(TRASH_DIR);
        if (!Files.isDirectory(trashRoot)) return List.of();
        var out = new ArrayList<TrashItem>();
        try (var files = Files.walk(trashRoot)) {
            for (Path p : files.filter(Files::isRegularFile).toList()) {
                String name = p.getFileName().toString();
                if (!name.endsWith(".obj")) continue;
                String rel = trashRoot.relativize(p).toString().replace('\\', '/');
                // <bucket>/<key...>/<id>.obj
                int first = rel.indexOf('/');
                int last = rel.lastIndexOf('/');
                if (first <= 0 || last <= first) continue;
                String bucket = rel.substring(0, first);
                String key = rel.substring(first + 1, last);
                String id = name.substring(0, name.length() - 4);
                out.add(new TrashItem(bucket, key, id, Files.size(p),
                    Files.getLastModifiedTime(p).toInstant()));
            }
        }
        out.sort(Comparator.comparing(TrashItem::deletedAt).reversed());
        return List.copyOf(out);
    }

    /** 将回收站条目恢复到原 key；目标已存在时拒绝覆盖。 */
    public boolean restore(String bucket, String key, String id) throws IOException {
        if (id == null || !id.matches("[A-Za-z0-9._-]+")) {
            throw new IOException("非法回收站 id");
        }
        writeLock.lock();
        try {
            Path trash = root.resolve(TRASH_DIR).resolve(bucket).resolve(key)
                .resolve(id + ".obj");
            if (!Files.isRegularFile(trash)) return false;
            Path target = resolve(bucket, key);
            if (Files.exists(target)) throw new IOException("目标对象已存在，拒绝覆盖: " + key);
            Files.createDirectories(target.getParent());
            move(trash, target);
            Path trashMeta = trash.resolveSibling(id + ".obj.meta");
            if (Files.isRegularFile(trashMeta)) {
                move(trashMeta, metaPath(bucket, key));
            }
            return true;
        } finally {
            writeLock.unlock();
        }
    }

    /** 清理早于 cutoff 的回收站对象，返回删除文件数。 */
    public int purgeTrash(java.time.Instant cutoff) throws IOException {
        Path trashRoot = root.resolve(TRASH_DIR);
        if (!Files.isDirectory(trashRoot)) return 0;
        int removed = 0;
        try (var files = Files.walk(trashRoot)) {
            for (Path p : files.filter(Files::isRegularFile).toList()) {
                if (Files.getLastModifiedTime(p).toInstant().isBefore(cutoff)) {
                    Files.deleteIfExists(p);
                    removed++;
                }
            }
        }
        return removed;
    }

    private long bucketBytesExcluding(String bucket, Path target) throws IOException {
        if (bucketLimitBytes(bucket) <= 0) return 0;
        long total = bucketBytes(bucket);
        if (Files.isRegularFile(target)) total -= Files.size(target);
        return Math.max(0, total);
    }

    private static void move(Path from, Path to) throws IOException {
        Files.createDirectories(to.getParent());
        try {
            Files.move(from, to, StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE);
        } catch (java.nio.file.AtomicMoveNotSupportedException e) {
            Files.move(from, to, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    @Override
    public List<ObjectInfo> list(String bucket, String prefix) throws IOException {
        String safePrefix = prefix == null ? "" : prefix;
        Path dir = resolveBucket(bucket);
        if (!Files.isDirectory(dir)) return List.of();
        var out = new ArrayList<ObjectInfo>();
        try (var stream = Files.walk(dir)) {
            for (var it = stream.filter(Files::isRegularFile).iterator(); it.hasNext(); ) {
                Path p = it.next();
                String key = dir.relativize(p).toString().replace('\\', '/');
                if (!key.startsWith(safePrefix)) continue;
                if (key.endsWith(".tmp")) continue;
                out.add(new ObjectInfo(key, Files.size(p), Files.getLastModifiedTime(p).toInstant()));
            }
        }
        out.sort(DESIRED_ORDER);
        return out;
    }

    /** 与二参 list 相同的顺序：modifiedAt 降序、同时间按 key 升序。 */
    private static final Comparator<ObjectInfo> DESIRED_ORDER = Comparator
        .comparing(ObjectInfo::modifiedAt).reversed()
        .thenComparing(ObjectInfo::key);

    /**
     * 文件级四参分页：遍历目录但只在内存保留前 {@code offset + limit} 条候选
     * （有界最大堆），不再先把整个 bucket 读进 List 再切片。二参 list 仍返回全部，
     * 保留旧调用兼容；大目录/大 bucket 调用方应显式使用本方法。
     */
    @Override
    public List<ObjectInfo> list(String bucket, String prefix, int limit, int offset)
            throws IOException {
        String safePrefix = prefix == null ? "" : prefix;
        Path dir = resolveBucket(bucket);
        if (!Files.isDirectory(dir)) return List.of();
        int max = limit <= 0 ? ObjectStoragePort.DEFAULT_LIST_LIMIT : limit;
        int skip = Math.max(0, offset);
        long keepLong = (long) skip + max;
        int keep = (int) Math.min(Integer.MAX_VALUE, Math.max(1, keepLong));
        // 堆顶是最差条目（modifiedAt 最早；同时间 key 更大），比堆顶好的才替换。
        var heap = new java.util.PriorityQueue<ObjectInfo>(Math.min(keep, 1024) + 1,
            (a, b) -> {
                int byTime = a.modifiedAt().compareTo(b.modifiedAt());
                if (byTime != 0) return byTime;
                return b.key().compareTo(a.key());
            });
        try (var stream = Files.walk(dir)) {
            for (var it = stream.filter(Files::isRegularFile).iterator(); it.hasNext(); ) {
                Path p = it.next();
                String key = dir.relativize(p).toString().replace('\\', '/');
                if (!key.startsWith(safePrefix)) continue;
                if (key.endsWith(".tmp")) continue;
                var info = new ObjectInfo(key, Files.size(p),
                    Files.getLastModifiedTime(p).toInstant());
                if (heap.size() < keep) {
                    heap.offer(info);
                } else if (heap.peek() != null && DESIRED_ORDER.compare(info, heap.peek()) < 0) {
                    heap.poll();
                    heap.offer(info);
                }
            }
        }
        var kept = new ArrayList<>(heap);
        kept.sort(DESIRED_ORDER);
        if (skip >= kept.size()) return List.of();
        return List.copyOf(kept.subList(skip, Math.min(kept.size(), skip + max)));
    }

    /** 全量完整性审计；只读，不修改对象。 */
    public AuditResult audit() throws IOException {
        long objects = 0, bytes = 0, missingMetadata = 0, corrupt = 0;
        var issues = new ArrayList<String>();
        var buckets = new java.util.LinkedHashMap<String, BucketUsage>();
        if (Files.isDirectory(root)) {
            try (var dirs = Files.list(root)) {
                for (Path bucketDir : dirs.filter(Files::isDirectory).toList()) {
                    String bucket = bucketDir.getFileName().toString();
                    if (META_DIR.equals(bucket) || bucket.startsWith(".")) continue;
                    if (!bucket.matches("[A-Za-z0-9_-]+")) continue;
                    long bucketObjects = 0, bucketBytes = 0;
                    try (var files = Files.walk(bucketDir)) {
                        for (Path file : files.filter(Files::isRegularFile).toList()) {
                            String key = bucketDir.relativize(file).toString().replace('\\', '/');
                            if (key.endsWith(".tmp")) continue;
                            objects++;
                            bucketObjects++;
                            try {
                                long size = Files.size(file);
                                bucketBytes += size;
                                bytes += size;
                                if (!Files.isRegularFile(metaPath(bucket, key))) {
                                    missingMetadata++;
                                }
                                get(bucket, key);
                            } catch (IOException e) {
                                corrupt++;
                                if (issues.size() < 100) {
                                    issues.add(bucket + "/" + key + ": " + e.getMessage());
                                }
                            }
                        }
                    }
                    buckets.put(bucket, new BucketUsage(bucketObjects, bucketBytes));
                }
            }
        }
        long orphanMetadata = auditOrphanMetadata(issues);
        return new AuditResult(objects, bytes, missingMetadata, corrupt,
            orphanMetadata, List.copyOf(issues), Map.copyOf(buckets));
    }

    public record BucketUsage(long objects, long bytes) {}

    public record AuditResult(long objects, long bytes, long missingMetadata,
                              long corrupt, long orphanMetadata, List<String> issues,
                              Map<String, BucketUsage> buckets) {
        public boolean healthy() {
            return corrupt == 0 && orphanMetadata == 0;
        }
    }

    private long auditOrphanMetadata(List<String> issues) throws IOException {
        Path meta = root.resolve(META_DIR);
        if (!Files.isDirectory(meta)) return 0;
        long orphans = 0;
        try (var files = Files.walk(meta)) {
            for (Path p : files.filter(Files::isRegularFile).toList()) {
                String rel = meta.relativize(p).toString().replace('\\', '/');
                if (!rel.endsWith(META_SUFFIX)) continue;
                String without = rel.substring(0, rel.length() - META_SUFFIX.length());
                int slash = without.indexOf('/');
                if (slash <= 0) continue;
                String bucket = without.substring(0, slash);
                String key = without.substring(slash + 1);
                Path object = root.resolve(bucket).resolve(key).normalize();
                if (!Files.isRegularFile(object)) {
                    orphans++;
                    if (issues.size() < 100) issues.add("orphan metadata: " + rel);
                }
            }
        }
        return orphans;
    }

    public Optional<String> checksum(String bucket, String key) throws IOException {
        Path meta = metaPath(bucket, key);
        if (!Files.isRegularFile(meta)) return Optional.empty();
        String line = Files.readString(meta);
        int tab = line.indexOf('\t');
        return tab > 0 ? Optional.of(line.substring(0, tab)) : Optional.empty();
    }

    private void verifyChecksum(String bucket, String key, byte[] data) throws IOException {
        Optional<String> expected = checksum(bucket, key);
        if (expected.isEmpty()) return; // 兼容没有 .meta 的历史对象
        String actual = sha256(data);
        if (!expected.get().equals(actual)) {
            throw new IOException("对象校验失败（SHA-256 不匹配）: " + bucket + "/" + key);
        }
    }

    private Path writeMetaTemp(String bucket, String key, String digest, long size,
                               String contentType) throws IOException {
        Path meta = metaPath(bucket, key);
        Files.createDirectories(meta.getParent());
        String line = digest + "\t" + size + "\t"
            + (contentType == null ? "" : contentType.replace('\n', ' ')) + "\n";
        Path tmp = Files.createTempFile(meta.getParent(), ".meta-", ".tmp");
        try {
            Files.writeString(tmp, line);
            try (FileChannel ch = FileChannel.open(tmp, StandardOpenOption.WRITE)) {
                ch.force(true);
            }
            return tmp;
        } catch (IOException | RuntimeException e) {
            Files.deleteIfExists(tmp);
            throw e;
        }
    }

    /** 同时替换对象与 .meta；任一失败回滚旧对象/旧元数据，避免新对象配旧校验和。 */
    private static void installWithMeta(Path tmpObject, Path tmpMeta, Path file, Path meta)
            throws IOException {
        Path objBackup = null;
        Path metaBackup = null;
        try {
            if (Files.isRegularFile(file)) {
                objBackup = Files.createTempFile(file.getParent(), ".obj-bak-", ".tmp");
                Files.move(file, objBackup, StandardCopyOption.REPLACE_EXISTING);
            }
            if (Files.isRegularFile(meta)) {
                metaBackup = Files.createTempFile(meta.getParent(), ".meta-bak-", ".tmp");
                Files.move(meta, metaBackup, StandardCopyOption.REPLACE_EXISTING);
            }
            move(tmpObject, file);
            move(tmpMeta, meta);
        } catch (IOException | RuntimeException e) {
            try { Files.deleteIfExists(file); } catch (IOException ignored) { }
            try { Files.deleteIfExists(meta); } catch (IOException ignored) { }
            try { if (objBackup != null) move(objBackup, file); } catch (IOException ignored) { }
            try { if (metaBackup != null) move(metaBackup, meta); } catch (IOException ignored) { }
            throw e;
        } finally {
            if (objBackup != null) Files.deleteIfExists(objBackup);
            if (metaBackup != null) Files.deleteIfExists(metaBackup);
        }
    }

    private static String sha256(byte[] data) throws IOException {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IOException("当前 JVM 不支持 SHA-256", e);
        }
    }

    private Path resolveBucket(String bucket) throws IOException {
        if (bucket == null || !bucket.matches("[A-Za-z0-9_-]+")) {
            throw new IOException("bucket 非法: " + bucket);
        }
        Path dir = root.resolve(bucket).normalize();
        if (!dir.startsWith(root)) throw new IOException("bucket 越界: " + bucket);
        return dir;
    }

    private Path resolve(String bucket, String key) throws IOException {
        Path bucketDir = resolveBucket(bucket);
        if (key == null || key.isBlank() || key.contains("..") || key.startsWith("/")
                || key.contains("\\") || key.contains("\u0000")) {
            throw new IOException("object key 非法: " + key);
        }
        Path target = bucketDir.resolve(key).normalize();
        if (!target.startsWith(bucketDir)) throw new IOException("object key 越界: " + key);
        return target;
    }

    private Path metaPath(String bucket, String key) throws IOException {
        Path metaRoot = root.resolve(META_DIR).resolve(bucket).normalize();
        if (!metaRoot.startsWith(root.resolve(META_DIR))) {
            throw new IOException("object key 越界: " + key);
        }
        Path target = metaRoot.resolve(key + META_SUFFIX).normalize();
        if (!target.startsWith(metaRoot)) throw new IOException("object key 越界: " + key);
        return target;
    }
}
