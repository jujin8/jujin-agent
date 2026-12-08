package com.jujin.agent.local.storage.db;

import com.jujin.agent.config.StoragePaths;
import com.jujin.agent.config.StoreFormat;
import com.jujin.freeway.db.Database;
import com.jujin.freeway.db.PoolConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import com.jujin.agent.storage.port.FactorRow;
import com.jujin.agent.storage.port.MarketContextRow;
import com.jujin.agent.storage.port.SnapshotRow;
import com.jujin.agent.storage.port.TechRow;

/**
 * SQLite 兼容性基线 —— 换库前先在目标引擎上把真实 store 跑通。
 *
 * <p>不写"玩具表"，直接实例化生产 store（{@code MarketDailyStore} /
 * {@code PrecomputedFactorStore} / {@code FinDataStore}）并走一遍读写，
 * 因为换库的风险全在**真实 DDL 与真实 SQL**上：
 * <ul>
 *   <li>{@code CLOB} / {@code DECIMAL(p,s)} / {@code TIMESTAMP DEFAULT CURRENT_TIMESTAMP} 的类型亲和</li>
 *   <li>{@code upsertClause} 在 sqlite 方言下的 {@code ON CONFLICT … EXCLUDED} 是否被接受</li>
 *   <li>{@code LocalDate} 参数的绑定与回读</li>
 *   <li>BLOB payload 的字节保真</li>
 * </ul>
 *
 * <p>本测试保持"双引擎可跑"：存在即证明迁移路径可行，也是迁移后防止回退的护栏。
 */
class SqliteCompatibilityTest {

    private static final LocalDate D = LocalDate.of(2024, 6, 3);

    @Test
    void dialectIsDetectedAsSqlite(@TempDir Path dir) throws Exception {
        var db = sqlite(dir.resolve("probe.db"));
        try {
            assertEquals("sqlite", db.dialect().dialectId(), "jdbc:sqlite: 必须判定为 sqlite 方言");
            assertTrue(db.dialect().upsertClause(List.of("k"), List.of("v"))
                .contains("ON CONFLICT"), "sqlite upsert 必须是 ON CONFLICT 语法");
        } finally {
            db.close();
        }
    }

    /** 真实 store：日快照 BLOB 的编码/解码 + upsert 覆盖 + 区间读。 */
    @Test
    void marketDailyStore_worksOnSqlite(@TempDir Path dir) throws Exception {
        var db = sqlite(dir.resolve("market.db"));
        try {
            PublicDatabases.migrate(db, StoragePaths.DB_QUOTE);
            // 价格真身在 bars（2026-11-06 起）；daily_universe 只存标记
            var bars = new QuoteBars(db);
            bars.upsert(List.of(
                new KlineStore.Bar(D, java.math.BigDecimal.valueOf(1590.0),
                    java.math.BigDecimal.valueOf(1610.2), java.math.BigDecimal.valueOf(1585.1),
                    java.math.BigDecimal.valueOf(1600.5), 2_000_000L,
                    java.math.BigDecimal.valueOf(3.2e9))), "600519", com.jujin.agent.storage.Market.CN, "D", false);
            bars.upsert(List.of(
                new KlineStore.Bar(D, java.math.BigDecimal.ONE,
                    java.math.BigDecimal.ONE, java.math.BigDecimal.ONE,
                    java.math.BigDecimal.ONE, 0L, java.math.BigDecimal.ZERO)),
                "000001", com.jujin.agent.storage.Market.CN, "D", false);
            var store = new MarketDailyStore(db, bars);
            var rows = List.of(
                new SnapshotRow("600519", D, false, true, true,
                    1600.5, 1590.0, 1610.2, 1585.1, 2_000_000L, 3.2e9),
                new SnapshotRow("000001", D, true, false, false,
                    0, 0, 0, 0, 0L, 0));

            store.upsertDailyChunk(D, rows);
            var read = store.getDailyChunk(D).orElseThrow();
            assertEquals(2, read.size());
            assertEquals(1600.5, read.get("600519").closePrice(), 1e-9);
            assertEquals(2_000_000L, read.get("600519").volume());
            assertTrue(read.get("000001").isSt());

            // upsert 覆盖（同主键）
            store.upsertDailyChunk(D, List.of(new SnapshotRow(
                "600519", D, false, true, true, 1700.0, 1600.0, 1710.0, 1590.0, 3_000_000L, 4e9)));
            // 2026-11-06 起：行数由 **bars** 决定（两只票各一根），标记覆盖不新增行。
            // 旧断言（=1）是 BLOB 时代的"一个 as_of 一条记录"，语义已变。
            assertEquals(2, store.getDailyChunk(D).orElseThrow().size(),
                "标记覆盖不得新增行；行数由 bars 决定");

            // 矩阵读 + 区间读
            assertNotNull(store.getDailyChunkMatrix(D).orElseThrow());
            assertTrue(store.getAllChunkMatrices(D, D).containsKey(D));

            // market_context 的 DECIMAL + 行类型列
            store.upsertMarketContext(new MarketContextRow(
                D, 62, -8.5, 1, 0.012, java.util.Map.of("银行", 0.5)));
            var ctx = store.getMarketContext(D).orElseThrow();
            assertEquals(62, ctx.timingScore(), 1e-9);
            assertEquals(1, ctx.trendRegime());
            store.upsertMarketContext(new MarketContextRow(
                D, 55, -9.5, 0, 0.02, java.util.Map.of()));   // upsert 覆盖
            assertEquals(55, store.getMarketContext(D).orElseThrow().timingScore(), 1e-9);
        } finally {
            db.close();
        }
    }

    /** 因子/技术指标：CLOB 列与 JSON 文本的往返 + batch upsert。 */
    @Test
    void precomputedFactorStore_worksOnSqlite(@TempDir Path dir) throws Exception {
        var db = sqlite(dir.resolve("factors.db"));
        try {
            PublicDatabases.migrate(db, StoragePaths.DB_FACTOR);
        var store = new PrecomputedFactorStore(db);
            store.upsertFactors("600519", D, java.util.Map.of("pe", 12.3), 1);
            store.upsertFactors("600519", D, java.util.Map.of("pe", 13.4), 2); // 覆盖
            var got = store.getFactors("600519", D);
            assertNotNull(got);
            assertEquals(13.4, got.get("pe"), 1e-9, "TEXT 列必须可回读，实得 " + got);

            store.upsertTech("600519", D, "{\"ma20\":1610.0}");
            assertEquals(1610.0,
                store.getAllTechForDate(D).get("600519").get("ma20"), 1e-9,
                "技术指标 JSON 必须可回读");

            store.upsertFactorsBatch(List.of(
                new FactorRow("000001", D, java.util.Map.of("pe", 8.0), 1)));
            store.upsertTechBatch(List.of(
                new TechRow("000001", D, "{\"ma20\":11.1}")));
            assertNotNull(store.getFactors("000001", D), "batch upsert 必须可用");
            assertNotNull(store.getAllTechForDate(D).get("000001"), "tech batch upsert 必须可用");
        } finally {
            db.close();
        }
    }

    /** 版本键值表（StoreFormat）的 upsert 路径。 */
    @Test
    void storeFormat_ensureDbVersion_worksOnSqlite(@TempDir Path dir) throws Exception {
        var db = sqlite(dir.resolve("meta.db"));
        try {
            StoreFormat.ensureDbVersion(db, "schema:test", 3);
            assertEquals(3, StoreFormat.dbVersion(db, "schema:test"));
            // 幂等：同版本再写一次不得抛错
            StoreFormat.ensureDbVersion(db, "schema:test", 3);
            assertEquals(3, StoreFormat.dbVersion(db, "schema:test"));
        } finally {
            db.close();
        }
    }

    /**
     * 财报：日期函数是换库的硬阻塞（H2 的 {@code EXTRACT}/{@code DATEADD} → SQLite 的
     * {@code strftime}/{@code date()}）。本测试用**真实可用性判定**验证改写正确：
     * 未到披露日的财报必须读不到（防前视），到期后必须读到。
     */
    @Test
    void finDataStore_dateAvailability_worksOnSqlite(@TempDir Path dir) throws Exception {
        var db = sqlite(dir.resolve("fin.db"));
        try {
            PublicDatabases.migrate(db, StoragePaths.DB_FUNDAMENTAL);
        var store = new FinDataStore(db);
            // 2024 Q1（3-31 报告期），真实披露日 2024-04-28
            store.upsert("600519", List.of(new com.jujin.agent.storage.model.FinIndicator(
                "2024-03-31", "2024-04-28", "Q1",
                4.6e10, 18.0, 2.4e10, 15.0, 91.0, 52.0, 12.0, 6.0, 19.5, 160.0, 18.0, 1.5, 6.2, 1.7e11, 1.4e11)));

            // 披露日之前：看不到（用真实 publishLagDays=0）
            assertEquals(0, store.queryHistory("600519", LocalDate.of(2024, 4, 27), 0, 8).size(),
                "披露日之前不得读到该期财报（防前视）");
            // 披露日之后：看得到
            assertEquals(1, store.queryHistory("600519", LocalDate.of(2024, 4, 28), 0, 8).size(),
                "披露日当天起应可读");

            assertEquals(LocalDate.of(2024, 3, 31), store.latestDate("600519", LocalDate.of(2024, 5, 1)).orElseThrow());
            assertNotNull(store.query("600519", LocalDate.of(2024, 5, 1)));

            // upsert 覆盖：同 (code, report_date) 更新不新增行
            store.upsert("600519", List.of(new com.jujin.agent.storage.model.FinIndicator(
                "2024-03-31", "2024-04-28", "Q1",
                5.0e10, 19.0, 2.6e10, 16.0, 91.5, 53.0, 12.5, 6.2, 20.0, 162.0, 18.0, 1.6, 6.3, 1.75e11, 1.45e11)));
            assertEquals(1, store.count("600519"), "同主键 upsert 不得新增行");
        } finally {
            db.close();
        }
    }

    /**
     * SQLite 并发前置：WAL + busy_timeout 必须能从 JDBC URL 生效。
     * 单写者模型下，没有 WAL 会把读全部阻塞在写期间；没有 busy_timeout 会立即 SQLITE_BUSY。
     */
    @Test
    void walAndBusyTimeout_takeEffectFromUrl(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("pragma.db");
        Files.createDirectories(file.getParent());
        var db = Database.create(PoolConfig.defaults(
            "jdbc:sqlite:" + file
                + "?journal_mode=WAL&busy_timeout=5000&synchronous=NORMAL&foreign_keys=ON",
            "sqlite", ""));
        try {
            String journal = db.query("PRAGMA journal_mode").one(String.class).orElse("");
            assertEquals("wal", journal.toLowerCase(), "WAL 必须生效（返回 " + journal + "）");
            int busy = db.query("PRAGMA busy_timeout").one(Integer.class).orElse(-1);
            assertEquals(5000, busy, "busy_timeout 必须生效");
            // WAL 模式会额外生成 -wal 文件
            assertTrue(Files.exists(Path.of(file + "-wal")) || journal.equalsIgnoreCase("wal"));
        } finally {
            db.close();
        }
    }

    // ── helpers ─────────────────────────────────────────────

    private static Database sqlite(Path file) throws Exception {
        Files.createDirectories(file.getParent());
        // SQLite 无用户名概念，但 PoolConfig 要求非空 —— 传占位值（驱动忽略）
        return Database.create(PoolConfig.defaults("jdbc:sqlite:" + file, "sqlite", ""));
    }
}
