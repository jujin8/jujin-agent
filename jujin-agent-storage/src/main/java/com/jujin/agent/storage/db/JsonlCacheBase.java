package com.jujin.agent.storage.db;

import com.jujin.agent.storage.StoreFormat;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Base class for JSONL caches with serialized write access.
 *
 * <p>Each cache instance holds a single-thread executor to serialize
 * all append operations, preventing concurrent writes from interleaving lines.
 *
 * <p>首次创建文件时写入 {@link StoreFormat} 元头行（{"_meta":{"v":1,"kind":<类名>}}）
 * 记录格式版本；读侧依赖"date 键索引 + 无 date 行跳过"契约，头行对全部现有读取路径透明。
 *
 * <p>Subclasses should call {@link #appendAsync(Path, String)} instead of
 * directly writing to files.
 */
public abstract class JsonlCacheBase {

    private static final Logger LOG = LoggerFactory.getLogger(JsonlCacheBase.class);

    /** 格式版本 — 记录字段语义变更时递增（见 {@link StoreFormat}）。 */
    protected int formatVersion() { return 1; }

    /** 格式名（写入头行）— 默认取类名，可覆盖为稳定名称。 */
    protected String formatKind() { return getClass().getSimpleName(); }

    /** 单文件超过该大小后滚动归档（缓存类可安全重建，旧数据进 .1 归档）。 */
    private static final long MAX_FILE_SIZE_BYTES = 100L * 1024 * 1024;

    /**
     * 串行写执行器 — 有界队列（10K）+ CallerRunsPolicy 背压：
     * 采集突发时调用方（虚拟线程）代为执行而非无限堆积内存（历史缺陷：无界队列）。
     */
    private final ExecutorService writeExecutor = new java.util.concurrent.ThreadPoolExecutor(
        1, 1, 0L, java.util.concurrent.TimeUnit.MILLISECONDS,
        new java.util.concurrent.ArrayBlockingQueue<>(10_000),
        r -> Thread.ofPlatform().daemon(true)
            .name(getClass().getSimpleName() + "-writer").unstarted(r),
        new java.util.concurrent.ThreadPoolExecutor.CallerRunsPolicy());

    /**
     * Append content to a file asynchronously in a serialized manner.
     * All writes to the same cache instance are queued and executed sequentially.
     *
     * @param file the target JSONL file
     * @param content the content to append (should include trailing newline)
     */
    protected void appendAsync(Path file, String content) {
        if (content == null || content.isBlank()) return;

        writeExecutor.submit(() -> {
            try {
                try {
                    rollIfNeeded(file);
                } catch (IOException rollErr) {
                    // 滚动失败（另一进程占用/权限）— 不丢本次数据，仍追加到原文件
                    LOG.warn("{} roll failed for {} ({}), appending anyway",
                        getClass().getSimpleName(), file.getFileName(), rollErr.getMessage());
                }
                StoreFormat.writeMetaIfAbsent(file, formatKind(), formatVersion());
                Files.writeString(file, content,
                    StandardOpenOption.CREATE,
                    StandardOpenOption.APPEND);
            } catch (IOException e) {
                LOG.warn("{} append failed for {}: {}",
                    getClass().getSimpleName(), file.getFileName(), e.getMessage());
            }
        });
    }

    /** 向手工拼的 JSONL 对象追加一个数值字段；null 跳过，避免写出 `"key":null` 污染因子读取。 */
    protected static void appendNum(StringBuilder sb, String key, java.math.BigDecimal v) {
        if (v == null) return;
        sb.append(',').append('"').append(key).append("\":")
            .append(v.stripTrailingZeros().toPlainString());
    }

    /** 文件超限时滚动：当前文件 → {@code name.1.jsonl}（保留一份归档，防无限膨胀）。 */
    private static void rollIfNeeded(Path file) throws IOException {
        long size = Files.exists(file) ? Files.size(file) : 0;
        if (size < MAX_FILE_SIZE_BYTES) return;
        Path archive = file.resolveSibling(file.getFileName() + ".1");
        Files.move(file, archive, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        LOG.info("{} rolled to {} ({} bytes)", file.getFileName(), archive.getFileName(), size);
    }

    /**
     * Shutdown the write executor and wait for pending writes to complete.
     * Call this during application shutdown.
     */
    public void close() {
        writeExecutor.shutdown();
        try {
            if (!writeExecutor.awaitTermination(5, TimeUnit.SECONDS)) {
                LOG.warn("{} write executor did not terminate in time, forcing shutdown",
                    getClass().getSimpleName());
                writeExecutor.shutdownNow();
            }
        } catch (InterruptedException e) {
            writeExecutor.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }
}
