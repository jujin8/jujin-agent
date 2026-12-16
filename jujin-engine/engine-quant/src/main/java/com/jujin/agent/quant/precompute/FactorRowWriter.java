package com.jujin.agent.quant.precompute;

import com.jujin.agent.storage.port.FactorRow;
import com.jujin.agent.storage.port.FactorStorePort;
import com.jujin.agent.storage.port.FactorWriteSessionPort;
import com.jujin.agent.storage.port.MarketSnapshotPort;
import com.jujin.agent.storage.port.SnapshotRow;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 预计算结果的写端 —— 单 writer 线程、有界队列、因子批写 + 快照按日聚合。
 *
 * <p>从 {@link FactorPrecomputeService} 抽出。为什么必须有这一层：旧实现把全部结果行
 * 驻留内存（384 天≈12GB、954 天≈30GB+），OOM/GC 悬崖；现在内存占用 O(批次)，
 * 计算与落盘流水线并行。
 *
 * <p>两条不能改的约束：
 * <ul>
 *   <li><b>写入失败必须 fail-fast</b>：否则生产端会永久阻塞在满队列上，主线程 join 永不返回；</li>
 *   <li><b>快照必须最后整体写</b>：分批 MERGE 同一日期会丢掉前批行（928/954 天 chunk <1000 行的
 *       历史缺陷），所以按日期聚合、全部到齐后一次写 chunk。</li>
 * </ul>
 */
final class FactorRowWriter {

    private static final Logger LOG = LoggerFactory.getLogger(FactorRowWriter.class);

    /** 边算边写：writer 单批次行数（与 SQLite 批量写粒度一致）。 */
    private static final int WRITE_BATCH_SIZE = 5000;

    /** 队列哨兵：通知 writer 线程收尾。 */
    private static final StockFactorCalculator.Result POISON =
        StockFactorCalculator.Result.empty();

    private final FactorStorePort store;
    private final MarketSnapshotPort marketStore;
    /** 写入会话：writer 线程写入必须经 runScoped 落到本次 staging ingest。 */
    private final FactorWriteSessionPort.Session session;
    private final LinkedBlockingQueue<StockFactorCalculator.Result> queue =
        new LinkedBlockingQueue<>(32);
    private final AtomicLong rowsWritten = new AtomicLong(0);
    private final AtomicReference<String> failure = new AtomicReference<>();
    private Thread writer;

    FactorRowWriter(FactorStorePort store, MarketSnapshotPort marketStore) {
        this(store, marketStore, FactorWriteSessionPort.INLINE_SESSION);
    }

    FactorRowWriter(FactorStorePort store, MarketSnapshotPort marketStore,
                    FactorWriteSessionPort.Session session) {
        this.store = store;
        this.marketStore = marketStore;
        this.session = session == null ? FactorWriteSessionPort.INLINE_SESSION : session;
    }

    /** 起 writer 线程；每批运行调用一次。 */
    void start() {
        writer = Thread.ofPlatform().name("pref-writer").daemon(true).start(this::drain);
    }

    /**
     * 提交一只股票的结果。
     *
     * @return false = writer 已失败，调用方应放弃本股结果、尽快收尾
     */
    boolean submit(StockFactorCalculator.Result result) throws InterruptedException {
        // 队列满时背压（writer 慢则计算端阻塞，内存不会堆积）；
        // writer 失败时不再阻塞，直接放弃本股结果，让主线程尽快收尾报错。
        while (!queue.offer(result, 2, TimeUnit.SECONDS)) {
            if (failure.get() != null) return false;
        }
        return true;
    }

    boolean failed() {
        return failure.get() != null;
    }

    /** 收尾：放哨兵、等落盘，把写侧错误/中断抛回主线程；不允许 writer 仍在运行时返回成功。 */
    void finish() {
        if (writer == null) return;
        boolean interrupted = false;
        try {
            while (!queue.offer(POISON, 2, TimeUnit.SECONDS)) {
                if (failure.get() != null) break;
            }
        } catch (InterruptedException e) {
            interrupted = true;
            failure.compareAndSet(null, "interrupted while flushing writer");
            writer.interrupt();
            LOG.warn("precompute interrupted while flushing writer: {}", e.getMessage());
        }
        while (writer.isAlive()) {
            try {
                writer.join();
            } catch (InterruptedException e) {
                interrupted = true;
                failure.compareAndSet(null, "interrupted while waiting writer");
                writer.interrupt();
            }
        }
        if (interrupted) Thread.currentThread().interrupt();
        LOG.info("SQLite write done ({} rows, streaming)", rowsWritten.get());
        if (failure.get() != null) {
            throw new IllegalStateException("预计算写入失败: " + failure.get());
        }
    }

    /** 主线程异常时中止 writer（不等业务完成），避免泄漏平台线程。 */
    void abort() {
        failure.compareAndSet(null, "precompute aborted");
        if (writer == null) return;
        queue.clear();
        writer.interrupt();
        boolean interrupted = false;
        while (writer.isAlive()) {
            try {
                writer.join();
            } catch (InterruptedException e) {
                interrupted = true;
                writer.interrupt();
            }
        }
        if (interrupted) Thread.currentThread().interrupt();
    }

    private void drain() {
        var factorBatch = new ArrayList<FactorRow>();
        // 快照行按日期聚合，全量驻留内存（7.5M 行 ≈ 1GB），
        // 全部股票算完后一次性写 chunk —— 分批 MERGE 覆盖同一日期会丢掉前批行。
        var chunkAccum = new HashMap<LocalDate, ArrayList<SnapshotRow>>();
        boolean completed = false;
        try {
            while (true) {
                var r = queue.take();
                if (r == POISON) {
                    completed = true;
                    break;
                }
                factorBatch.addAll(r.factors());
                if (factorBatch.size() >= WRITE_BATCH_SIZE) {
                    session.runScoped(() -> store.upsertFactorsBatch(factorBatch));
                    factorBatch.clear();
                }
                for (var row : r.snapshots()) {
                    chunkAccum.computeIfAbsent(row.asOf(), k -> new ArrayList<>(4096)).add(row);
                }
                rowsWritten.addAndGet(r.factors().size() + r.snapshots().size());
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Throwable t) {
            // 写入失败必须 fail-fast：否则生产者永久阻塞在队列上，主线程 join 永不返回
            fail(t, "预计算 writer 线程失败");
        } finally {
            // 只有收到哨兵且没有失败才写尾部批次/市场快照。失败/中止时 chunkAccum 只有
            // 处理到一半的股票，一旦写下去会把完整日快照覆盖成残缺快照（且会话不会回滚 market 库）。
            if (completed && failure.get() == null) {
                try {
                    if (!factorBatch.isEmpty()) {
                        session.runScoped(() -> store.upsertFactorsBatch(factorBatch));
                    }
                    writeChunks(chunkAccum);
                } catch (Throwable t) {
                    fail(t, "预计算 writer 收尾失败");
                }
            } else {
                LOG.warn("precompute writer 未正常完成，丢弃残余批次与 {} 个日期的部分快照",
                    chunkAccum.size());
                chunkAccum.clear();
            }
        }
    }

    private void fail(Throwable t, String what) {
        if (failure.get() == null) failure.set(String.valueOf(t.getMessage()));
        LOG.error("{}: {}", what, t.getMessage(), t);
    }

    /** 把按日期聚合的全量快照行一次性写入 market 库的 daily_chunk（每日期一个 BLOB）。 */
    private void writeChunks(Map<LocalDate, ArrayList<SnapshotRow>> pending) {
        if (pending.isEmpty()) return;
        if (marketStore == null) {
            pending.clear();
            return;
        }
        var dates = new ArrayList<>(pending.keySet());
        dates.sort(LocalDate::compareTo);
        long totalRows = 0;
        for (var rows : pending.values()) totalRows += rows.size();
        for (var d : dates) {
            var rows = pending.get(d);
            try {
                marketStore.upsertDailyChunk(d, rows);
            } catch (Exception ex) {
                fail(ex, "flush daily chunk failed " + d + " (" + rows.size() + " rows)");
                break;
            }
        }
        pending.clear();
        LOG.info("daily chunks written: {} days, {} rows", dates.size(), totalRows);
    }
}
