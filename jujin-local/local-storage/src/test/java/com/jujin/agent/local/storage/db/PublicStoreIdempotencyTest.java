package com.jujin.agent.local.storage.db;

import com.jujin.agent.config.StoragePaths;
import com.jujin.agent.storage.model.FinIndicator;
import com.jujin.freeway.db.Database;
import com.jujin.freeway.db.PoolConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import com.jujin.agent.storage.port.FactorRow;
import com.jujin.agent.storage.port.SnapshotRow;
import com.jujin.agent.storage.port.TechRow;

/**
 * **公开库的写入必须幂等** —— 这是"可重采"的唯一保障。
 *
 * <h2>为什么这条比"谁在写"更重要</h2>
 * `Database` 由框架的 `DbModule` 绑定，**任何 bean 一个 `@Inject` 就能拿到并写公开库**。
 * 所以"只有采集链路写"不是设计保证的，是没人这么写。真正会静默坏掉的是**写法**：
 * 一条无键 `INSERT` 就会让重采堆重复行 —— **重采一次脏一次，而且不报错**。
 *
 * <h2>判据</h2>
 * 同键写两次 → 行数不变、值被覆盖。三个公开 store 各自验一遍：
 * <ul>
 *   <li>{@link FinDataStore} —— 键 (code, report_date)</li>
 *   <li>{@link PrecomputedFactorStore} —— 键 (code, as_of)；技术指标同理</li>
 *   <li>{@link MarketDailyStore} —— 键 (as_of, code) 的快照 chunk</li>
 * </ul>
 *
 * <p>这些测试**故意不检查业务语义**（数值对不对由各自的解析测试负责），
 * 只钉一件事：重复写不会让公开库变大。
 */
class PublicStoreIdempotencyTest {

    private static Database sqlite(Path file) throws Exception {
        Files.createDirectories(file.getParent());
        return Database.create(PoolConfig.defaults(
            com.jujin.agent.config.StoragePaths.sqliteUrl(file),
            com.jujin.agent.config.StoragePaths.SQLITE_USER, ""));
    }

    private static int count(Database db, String table) {
        return db.query("SELECT COUNT(*) FROM " + table).one(Integer.class).orElse(-1);
    }

    // ── FinDataStore ────────────────────────────────────────

    private static FinIndicator fin(String reportDate, double revenue) {
        // 18 个字段（reportDate, noticeDate, reportType, 然后 15 个指标）—— 只关心 revenue 变化
        return new FinIndicator(reportDate, "2024-04-30", "Q1", revenue, 10.0,
            100.0, 8.0, 40.0, 20.0, 15.0, 10.0, 1.2, 12.0, 0.3,
            null, null, null, null);
    }

    @Test
    void finData_writesAreIdempotent(@TempDir Path dir) throws Exception {
        var db = sqlite(dir.resolve("pub.db"));
        try {
            PublicDatabases.migrate(db, StoragePaths.DB_FUNDAMENTAL);
        var store = new FinDataStore(db);
            store.upsert("600519", List.of(fin("2024-03-31", 100.0)));
            int afterFirst = count(db, "fin_data");

            store.upsert("600519", List.of(fin("2024-03-31", 100.0)));
            assertEquals(afterFirst, count(db, "fin_data"),
                "同键重复写不得新增行（否则重采一次脏一次）");

            // **覆盖语义**：同键新值必须生效。
            // 只断行数不够 —— 探针实测：无键 INSERT 会因主键冲突抛异常、被 try/catch 吞掉，
            // 行数照样不变，测试照样绿。所以要读回值。
            store.upsert("600519", List.of(fin("2024-03-31", 999.0)));
            assertEquals(afterFirst, count(db, "fin_data"), "覆盖也不得新增行");
            double revenue = db.query("SELECT revenue FROM fin_data WHERE code=:c AND report_date=:d")
                .bind("c", "600519")
                .bind("d", LocalDate.of(2024, 3, 31))
                .one(Double.class).orElse(-1.0);
            assertEquals(999.0, revenue, 1e-9,
                "同键重写必须覆盖（新值生效）—— 只断行数会漏掉「第二次写被静默吞掉」这种退化");
        } finally {
            db.close();
        }
    }

    // ── PrecomputedFactorStore ──────────────────────────────

    @Test
    void precomputedFactors_areIdempotent(@TempDir Path dir) throws Exception {
        var db = sqlite(dir.resolve("pub.db"));
        try {
            PublicDatabases.migrate(db, StoragePaths.DB_FACTOR);
        var store = new PrecomputedFactorStore(db);
            var asOf = LocalDate.of(2024, 6, 3);
            var rows = List.of(new FactorRow(
                "600519", asOf, Map.of("RSI", 55.0, "MOMENTUM", 0.3), 2));

            store.upsertFactorsBatch(rows);
            int afterFirst = count(db, "precomputed_factors");

            store.upsertFactorsBatch(rows);
            assertEquals(afterFirst, count(db, "precomputed_factors"),
                "因子按 (code, as_of) 幂等 —— 预计算每天重跑，绝不能越跑越多");
        } finally {
            db.close();
        }
    }

    @Test
    void technicalIndicators_areIdempotent(@TempDir Path dir) throws Exception {
        var db = sqlite(dir.resolve("pub.db"));
        try {
            PublicDatabases.migrate(db, StoragePaths.DB_FACTOR);
            var store = new PrecomputedFactorStore(db);
            var asOf = LocalDate.of(2024, 6, 3);
            var rows = List.of(new TechRow(
                "600519", asOf, "{\"rsi\":55}"));

            store.upsertTechBatch(rows);
            int afterFirst = count(db, "tech_indicators");
            store.upsertTechBatch(rows);
            assertEquals(afterFirst, count(db, "tech_indicators"));
        } finally {
            db.close();
        }
    }

    // ── MarketDailyStore ────────────────────────────────────

    private static SnapshotRow snap(String code, LocalDate asOf) {
        return new SnapshotRow(code, asOf, false, true, true,
            10.0, 9.5, 10.2, 9.4, 1_000L, 10_000.0);
    }

    @Test
    void dailyChunk_writesAreIdempotent(@TempDir Path dir) throws Exception {
        var db = sqlite(dir.resolve("pub.db"));
        try {
            PublicDatabases.migrate(db, StoragePaths.DB_QUOTE);
            // 价格真身在 bars（2026-11-06 起）：没有行情就没有行可读
            var asOf = LocalDate.of(2024, 6, 3);
            var bars = new QuoteBars(db);
            for (String code : new String[]{"600519", "000001"}) {
                bars.upsert(List.of(new KlineStore.Bar(asOf,
                    java.math.BigDecimal.TEN, java.math.BigDecimal.TEN,
                    java.math.BigDecimal.TEN, java.math.BigDecimal.TEN, 1000L,
                    java.math.BigDecimal.ONE)), code, com.jujin.agent.storage.Market.CN, "D", false);
            }
            var store = new MarketDailyStore(db, bars);
            var rows = List.of(snap("600519", asOf), snap("000001", asOf));

            store.upsertDailyChunk(asOf, rows);
            var first = store.getDailyChunk(asOf).orElseThrow();
            assertEquals(2, first.size());

            // 同一天重复写（采集重跑）→ 快照不应翻倍
            store.upsertDailyChunk(asOf, rows);
            var second = store.getDailyChunk(asOf).orElseThrow();
            assertEquals(2, second.size(),
                "同日快照重写必须幂等 —— 否则回测热路径读到重复标的");
        } finally {
            db.close();
        }
    }
}
