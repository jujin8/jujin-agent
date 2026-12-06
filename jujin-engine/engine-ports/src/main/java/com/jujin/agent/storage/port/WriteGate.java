package com.jujin.agent.storage.port;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * SQLite 写闸 —— 进程内单写者。
 *
 * <p><b>为什么需要</b>：SQLite 是单写者模型（同一时刻只有一个写事务）。
 * 换库后连接池仍是 20 条连接，多个连接同时写会在库级串行，冲突时依赖
 * {@code busy_timeout=5000} 退避 —— 表现为"没报错，但尾部延迟抖动、长批量写把
 * 短写堵死"。WAL 已让读不被写阻塞，所以**只剩写需要显式排队**。
 *
 * <p><b>为什么是公平锁</b>：默认非公平锁下，一个 5000 行的预计算批量写持锁期间，
 * 后续到达的短写（版本键、单日快照）可能被反复插队而长时间饥饿。`fair=true`
 * 让等待者按到达顺序获得写权，把"长批量的代价"平摊成可预期的排队。
 *
 * <p><b>为什么是静态单例</b>：SQLite 的写锁是**文件级**的，与连接、与 store 实例
 * 都无关；一个进程只有一个写者序列。做成注入式会让同一进程内出现多个互不知道的
 * 闸，等于没有。测试里各用各的临时库会共享此闸 —— 只是轻微串行，无正确性影响。
 *
 * <p><b>可重入</b>：批量方法内部会调用单行方法（如 {@code upsertMarketContextBatch}
 * 内嵌 {@code db.transaction} 里逐条 upsert），两者都过闸；{@link ReentrantLock}
 * 保证同线程重入不死锁。
 */
public final class WriteGate {

    private static final Logger LOG = LoggerFactory.getLogger(WriteGate.class);

    /** 批量写的分块大小：块之间释放写闸，让短写有机会插进来。 */
    public static final int DEFAULT_CHUNK = 500;

    private static final WriteGate SHARED = new WriteGate();

    private final ReentrantLock lock = new ReentrantLock(true);

    private WriteGate() {}

    /** 进程级唯一写闸。 */
    public static WriteGate shared() {
        return SHARED;
    }

    /** 在写闸内执行并返回结果。 */
    public <T> T write(Supplier<T> op) {
        lock.lock();
        try {
            return op.get();
        } finally {
            lock.unlock();
        }
    }

    /** 在写闸内执行（无返回值）。 */
    public void write(Runnable op) {
        lock.lock();
        try {
            op.run();
        } finally {
            lock.unlock();
        }
    }

    /**
     * 分块写：每块独立过闸，块间让出写权。
     *
     * <p>长批量（全市场因子 × 多日）如果一次性持锁，会把同期的短写（版本键、单日快照）
     * 堵到分钟级。分块后总时长不变，但短写的最坏等待从"整批"降到"一块"。
     *
     * @param items     待写行
     * @param chunkSize 每块行数（≤0 用 {@link #DEFAULT_CHUNK}）
     * @param op        单块写入动作（可能抛运行时异常，向上传播）
     */
    public <T> void writeChunked(List<T> items, int chunkSize, Consumer<List<T>> op) {
        if (items == null || items.isEmpty()) return;
        int size = chunkSize > 0 ? chunkSize : DEFAULT_CHUNK;
        if (items.size() <= size) {
            write(() -> op.accept(items));
            return;
        }
        int total = items.size();
        int done = 0;
        for (int from = 0; from < total; from += size) {
            int to = Math.min(from + size, total);
            List<T> chunk = new ArrayList<>(items.subList(from, to));
            write(() -> op.accept(chunk));
            done = to;
        }
        LOG.debug("[write-gate] chunked {} rows in blocks of {} (last block ended at {})",
            total, size, done);
    }

    /** 当前是否有线程持写权（诊断用）。 */
    public boolean isWriteInProgress() {
        return lock.isLocked();
    }

    /** 排队等写权的线程数（诊断用）。 */
    public int queuedWriters() {
        return lock.getQueueLength();
    }
}
