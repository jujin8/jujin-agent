package com.jujin.agent.local.storage.db;

import com.jujin.agent.storage.port.WriteGate;

import com.jujin.agent.config.StoragePaths;
import com.jujin.freeway.db.Database;
import com.jujin.freeway.db.PoolConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 写闸的**判别性**测试 —— 每个断言在拔掉写闸后都必须失败。
 *
 * <p>为什么单独一个类：第一版并发测试（8 线程 × 60 行）在 {@code busy_timeout=5000}
 * 下即便**没有**写闸也全绿 —— 轻竞争被退避吸收了，测试证明不了任何事。
 * 这一版专门构造"没闸就必然暴露"的条件：
 *
 * <ul>
 *   <li><b>串行性</b>：直接观测同一时刻的并发写者数 —— <b>唯一具判别力的断言</b>
 *       （旁路写闸后实测 max=12，必失败；不依赖时序与机器速度）</li>
 *   <li><b>冒烟</b>：高并发 + 紧 busy_timeout 下不丢行、不报错 ——
 *       已实测**不具判别力**（旁路后仍通过），仅证明常规压力下没坏</li>
 * </ul>
 */
class WriteGateDiscriminationTest {

    private static final LocalDate D = LocalDate.of(2024, 6, 3);

    /**
     * 核心断言：写闸内同一时刻只允许一个写者。
     * 无闸时 {@code maxConcurrent} 必然 &gt; 1 —— 这是"串行化"的定义性检查。
     */
    @Test
    void gateSerializesWriters_maxConcurrentIsOne() throws Exception {
        var gate = WriteGate.shared();
        final int threads = 12;
        var inFlight = new AtomicInteger();
        var maxConcurrent = new AtomicInteger();
        var pool = Executors.newFixedThreadPool(threads);
        var start = new CountDownLatch(1);

        List<Future<?>> futures = new ArrayList<>();
        for (int i = 0; i < threads; i++) {
            futures.add(pool.submit((Callable<Void>) () -> {
                start.await();
                for (int r = 0; r < 10; r++) {
                    gate.write(() -> {
                        int now = inFlight.incrementAndGet();
                        maxConcurrent.accumulateAndGet(now, Math::max);
                        sleep(2);                       // 拉长临界区，放大并发窗口
                        inFlight.decrementAndGet();
                    });
                }
                return null;
            }));
        }
        start.countDown();
        for (var f : futures) f.get(60, TimeUnit.SECONDS);
        pool.shutdownNow();

        assertEquals(1, maxConcurrent.get(),
            "写闸内并发写者数必须恒为 1；实测最大 " + maxConcurrent.get()
                + "（>1 说明闸没起作用）");
    }

    /**
     * 高并发 + 紧 {@code busy_timeout} 下的**冒烟**：不丢行、不报错。
     *
     * <p>⚠️ 实测如实记录：本用例**不具判别力** —— 把写闸旁路后它依然通过。
     * SQLite 单行写极快，16 线程 × 50 行在 100ms 退避窗口内仍能全部化解，
     * 不会冒 {@code SQLITE_BUSY}。所以它只证明"常规压力下没坏"，
     * 不证明"必须有写闸"。写闸的必要性由
     * {@link #gateSerializesWriters_maxConcurrentIsOne()} 以定义性方式保证。
     */
    @Test
    void highConcurrency_smoke_noLostRows(@TempDir Path dir) throws Exception {
        // busy_timeout 压到 100ms：没有写闸时，写冲突无法靠退避掩盖
        var db = sqlite(dir.resolve("tight.db"), "?journal_mode=WAL&busy_timeout=100&synchronous=NORMAL");
        try {
            PublicDatabases.migrate(db, StoragePaths.DB_FACTOR);
        var store = new PrecomputedFactorStore(db);
            final int writers = 16, perWriter = 50;
            var pool = Executors.newFixedThreadPool(writers);
            var start = new CountDownLatch(1);
            var failures = new AtomicInteger();

            List<Future<?>> futures = new ArrayList<>();
            for (int w = 0; w < writers; w++) {
                final int writer = w;
                futures.add(pool.submit((Callable<Void>) () -> {
                    start.await();
                    for (int i = 0; i < perWriter; i++) {
                        String code = String.format("%06d", writer * 1000 + i);
                        try {
                            store.upsertFactors(code, D, Map.of("pe", (double) i), 1);
                        } catch (Exception e) {
                            failures.incrementAndGet();
                        }
                    }
                    return null;
                }));
            }
            start.countDown();
            for (var f : futures) f.get(180, TimeUnit.SECONDS);
            pool.shutdownNow();

            assertEquals(0, failures.get(), "写闸下不得有写失败（busy_timeout 仅 100ms）");
            assertEquals(writers * perWriter, countRows(db, "precomputed_factors"),
                "行数必须精确（无丢写）");
        } finally {
            db.close();
        }
    }

    /** 分块工具：块大小决定块数；空列表不触发写入。 */
    @Test
    void writeChunked_splitsAndKeepsAllRows() {
        var gate = WriteGate.shared();
        var seen = new ArrayList<Integer>();
        List<Integer> items = new ArrayList<>();
        for (int i = 0; i < 1000; i++) items.add(i);

        gate.writeChunked(items, 300, chunk -> seen.add(chunk.size()));
        assertEquals(List.of(300, 300, 300, 100), seen);

        seen.clear();
        gate.writeChunked(List.<Integer>of(), 300, chunk -> seen.add(chunk.size()));
        assertTrue(seen.isEmpty(), "空输入不得触发写入");
    }

    // ── helpers ─────────────────────────────────────────────

    private static Database sqlite(Path file, String params) throws Exception {
        Files.createDirectories(file.getParent());
        return Database.create(PoolConfig.defaults(
            StoragePaths.SQLITE_URL_PREFIX + file + params, StoragePaths.SQLITE_USER, ""));
    }

    private static int countRows(Database db, String table) {
        return db.query("SELECT COUNT(*) FROM " + table).one(Integer.class).orElse(-1);
    }

    private static void sleep(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }
}
