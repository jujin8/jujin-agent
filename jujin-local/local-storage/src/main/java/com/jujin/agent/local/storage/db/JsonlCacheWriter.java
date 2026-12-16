package com.jujin.agent.local.storage.db;

import com.jujin.agent.config.StoreFormat;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * JSONL 缓存的串行写协作者 — 组合对象，不再作为缓存基类。
 *
 * <p>每个 writer 持有单线程执行器，保证同一缓存的 append 不交错；首次写文件时
 * 写入 {@link StoreFormat} 元头，文件超过 100MB 滚动为 `.1` 归档。
 */
public final class JsonlCacheWriter {

    private static final Logger LOG = LoggerFactory.getLogger(JsonlCacheWriter.class);
    private static final long MAX_FILE_SIZE_BYTES = 100L * 1024 * 1024;

    private final String kind;
    private final ExecutorService writeExecutor;

    public JsonlCacheWriter(Class<?> owner) {
        this.kind = owner.getSimpleName();
        this.writeExecutor = new java.util.concurrent.ThreadPoolExecutor(
            1, 1, 0L, TimeUnit.MILLISECONDS,
            new java.util.concurrent.ArrayBlockingQueue<>(10_000),
            r -> Thread.ofPlatform().daemon(true).name(kind + "-writer").unstarted(r),
            new java.util.concurrent.ThreadPoolExecutor.CallerRunsPolicy());
    }

    /** 异步追加一行；同一 writer 的写入串行执行。返回的 future 完成/失败可被需要去重清理的调用方观察。 */
    public java.util.concurrent.CompletableFuture<Void> appendAsync(Path file, String content) {
        if (content == null || content.isBlank()) {
            return java.util.concurrent.CompletableFuture.completedFuture(null);
        }
        try {
            return java.util.concurrent.CompletableFuture.runAsync(() -> {
                try {
                    try {
                        rollIfNeeded(file);
                    } catch (IOException rollErr) {
                        LOG.warn("{} roll failed for {} ({}), appending anyway",
                            kind, file.getFileName(), rollErr.getMessage());
                    }
                    StoreFormat.writeMetaIfAbsent(file, kind, 1);
                    Files.writeString(file, content,
                        StandardOpenOption.CREATE, StandardOpenOption.APPEND);
                } catch (IOException e) {
                    LOG.warn("{} append failed for {}: {}", kind, file.getFileName(), e.getMessage());
                    throw new java.util.concurrent.CompletionException(e);
                }
            }, writeExecutor);
        } catch (RuntimeException e) {
            LOG.warn("{} append submit failed for {}: {}", kind, file.getFileName(), e.getMessage());
            return java.util.concurrent.CompletableFuture.failedFuture(e);
        }
    }

    /** 向手工拼的 JSONL 对象追加一个数值字段；null 跳过。 */
    public static void appendNum(StringBuilder sb, String key, java.math.BigDecimal value) {
        if (value == null) return;
        sb.append(',').append('"').append(key).append("\":")
            .append(value.stripTrailingZeros().toPlainString());
    }

    /** 文件超限时滚动：当前文件 → {@code name.1}（保留一份归档）。 */
    private static void rollIfNeeded(Path file) throws IOException {
        long size = Files.exists(file) ? Files.size(file) : 0;
        if (size < MAX_FILE_SIZE_BYTES) return;
        Path archive = file.resolveSibling(file.getFileName() + ".1");
        Files.move(file, archive, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        LOG.info("{} rolled to {} ({} bytes)", file.getFileName(), archive.getFileName(), size);
    }

    /** 关闭写执行器并等待所有待写内容落盘。 */
    public void close() {
        writeExecutor.shutdown();
        try {
            if (!writeExecutor.awaitTermination(5, TimeUnit.SECONDS)) {
                LOG.warn("{} write executor did not terminate in time, forcing shutdown", kind);
                writeExecutor.shutdownNow();
            }
        } catch (InterruptedException e) {
            writeExecutor.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }
}
