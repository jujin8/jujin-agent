package com.jujin.agent.local.storage.db;

import com.jujin.agent.storage.port.WriteGate;

import com.jujin.agent.config.StoragePaths;
import com.jujin.freeway.db.Database;
import com.jujin.freeway.db.PoolConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.LocalDate;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * "重置预计算"只能清数据，**不能连表一起删**。
 *
 * <p>为什么这条值得单独测：建表权归 {@code db/schema/factor/V300__init.sql}，
 * 由 {@code _migrations_public} 账本执行一次。`truncateAll()` 曾 DROP 两张表却不再重建 ——
 * 迁移账本已记过 V300，重启也不会重跑，于是**重置一次之后，所有因子写入都撞
 * "no such table"**，而"重置"本来是个正常的运维动作。
 *
 * <p>`truncateTech()` 则用一份过时的内联 DDL 重建（缺 V300 后来加的 {@code caliber} 列），
 * 属于同一类"同一张表两处 DDL"的问题。
 */
class PrecomputedFactorStoreResetTest {

    @TempDir
    Path tmp;

    private Database db;
    private PrecomputedFactorStore store;

    private void open() {
        var file = tmp.resolve(StoragePaths.DB_FACTOR);
        db = Database.create(PoolConfig.defaults(
            StoragePaths.sqliteUrl(file), StoragePaths.SQLITE_USER, ""));
        // 生产同款：建表权唯一归属 db/schema/factor
        PublicDatabases.migrate(db, StoragePaths.DB_FACTOR);
        store = new PrecomputedFactorStore(db);
    }

    /** 重置后表还在，写入能继续。 */
    @Test
    void truncateAllKeepsTablesUsable() {
        open();
        var d = LocalDate.of(2024, 1, 2);
        store.upsertFactors("600519", d, Map.of("ROE", 12.0), 1);
        assertEquals(12.0, store.getFactors("600519", d).get("ROE"));

        store.truncateAll();
        assertTrue(store.getFactors("600519", d).isEmpty(), "重置应清空数据");

        assertDoesNotThrow(() -> store.upsertFactors("600519", d, Map.of("ROE", 9.0), 1),
            "重置后必须还能写入 —— 表是 schema 的，不该被 DROP 掉");
        assertEquals(9.0, store.getFactors("600519", d).get("ROE"));
    }

    /** 重置技术指标后，schema 里的列一个都不能少。 */
    @Test
    void truncateTechKeepsSchemaColumns() {
        open();
        var d = LocalDate.of(2024, 1, 2);
        store.upsertTech("600519", d, "{\"RSI\":50.0}");

        store.truncateTech();

        // caliber 是 V300 声明的列；按旧内联 DDL 重建就没了
        var columns = db.query("PRAGMA table_info(tech_indicators)")
            .list(com.jujin.freeway.db.Row.class).stream()
            .map(r -> r.asString("name")).toList();
        assertTrue(columns.contains("caliber"),
            "truncateTech 不得改变表结构（缺列: caliber，实际: " + columns + "）");
        assertDoesNotThrow(() -> store.upsertTech("600519", d, "{\"RSI\":51.0}"),
            "重置后必须还能写入技术指标");
    }

    /**
     * 截断必须**过写闸** —— 它曾是唯一绕过写闸的写路径。
     *
     * <p>验证方式是行为式的：另一个线程占住写闸，截断就应该被挡住；
     * 放行后才完成。只断言"实现了某个接口"证明不了这段代码真的进了闸。
     */
    @Test
    void truncateAll_goesThroughWriteGate() throws Exception {
        open();
        var gate = WriteGate.shared();
        var entered = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        Thread holder = new Thread(() -> gate.write(() -> {
            entered.countDown();
            try { release.await(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        }));
        holder.start();
        assertTrue(entered.await(5, java.util.concurrent.TimeUnit.SECONDS), "占闸线程应进入");

        var pool = java.util.concurrent.Executors.newSingleThreadExecutor();
        try {
            var f = pool.submit(store::truncateAll);
            assertThrows(java.util.concurrent.TimeoutException.class,
                () -> f.get(200, java.util.concurrent.TimeUnit.MILLISECONDS),
                "写闸被占时，截断不能完成（否则说明它没进闸）");
            release.countDown();
            f.get(10, java.util.concurrent.TimeUnit.SECONDS);   // 放行后应能完成
        } finally {
            release.countDown();
            pool.shutdownNow();
            holder.join(1000);
        }
    }
}
