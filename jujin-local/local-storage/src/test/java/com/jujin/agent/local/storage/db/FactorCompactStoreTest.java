package com.jujin.agent.local.storage.db;

import com.jujin.agent.config.StoragePaths;
import com.jujin.agent.storage.port.FactorRow;
import com.jujin.agent.storage.port.TechRow;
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

/**
 * v2 紧凑存储的双读/双写：
 * <ul>
 *   <li>v2 写 + auto 读；</li>
 *   <li>只有 JSON 时 auto 回落；</li>
 *   <li>新旧混存同日合并，v2 覆盖同 code；</li>
 *   <li>v2 空 map 不回落旧 JSON；</li>
 *   <li>latest/available/count 覆盖两表；清库保留 catalog。</li>
 * </ul>
 */
class FactorCompactStoreTest {

    private static final LocalDate D1 = LocalDate.of(2024, 6, 3);
    private static final LocalDate D2 = LocalDate.of(2024, 6, 4);

    private static Database factorDb(Path dir) throws Exception {
        var db = Database.create(PoolConfig.defaults(
            StoragePaths.sqliteUrl(dir.resolve("factor.db")),
            StoragePaths.SQLITE_USER, ""));
        PublicDatabases.migrate(db, StoragePaths.DB_FACTOR);
        return db;
    }

    private static int count(Database db, String table) {
        return db.query("SELECT COUNT(*) FROM " + table).one(Integer.class).orElse(-1);
    }

    @Test
    void v2WriteReadsBackInAutoMode(@TempDir Path dir) throws Exception {
        var db = factorDb(dir);
        try {
            var v2 = new PrecomputedFactorStore(db,
                PrecomputedFactorStore.ReadMode.AUTO, PrecomputedFactorStore.WriteMode.V2);
            var factors = Map.of("RSI", 55.123456, "MOMENTUM", -0.3, "CUSTOM_METRIC", 1.5);
            v2.upsertFactorsBatch(List.of(new FactorRow("600519", D1, factors, 3)));

            assertEquals(0, count(db, "precomputed_factors"), "V2 模式不写旧 JSON 表");
            assertEquals(1, count(db, "precomputed_factors_v2"));

            var auto = new PrecomputedFactorStore(db);   // 默认 AUTO / JSON
            assertEquals(PrecomputedFactorStore.ReadMode.AUTO, auto.readMode());
            assertEquals(factors, auto.getFactors("600519", D1),
                "auto 必须读 v2，且未知因子名经 catalog 自动追加");
            assertEquals(1, auto.getAllFactorsForDate(D1).size());
            assertEquals(factors, auto.getAllFactorsForDate(D1).get("600519"));
        } finally {
            db.close();
        }
    }

    @Test
    void dataVersionTracksLogicalRowsNotMtime(@TempDir Path dir) throws Exception {
        var db = factorDb(dir);
        try {
            var store = new PrecomputedFactorStore(db);
            var empty = store.dataVersion();
            store.upsertFactorsBatch(List.of(new FactorRow("600519", D1,
                Map.of("RSI", 42.0), 1)));
            var after = store.dataVersion();
            assertNotEquals(empty, after, "写入因子后逻辑版本必须变化");

            Files.setLastModifiedTime(dir.resolve("factor.db"),
                java.nio.file.attribute.FileTime.fromMillis(
                    Files.getLastModifiedTime(dir.resolve("factor.db")).toMillis() + 60_000L));
            assertEquals(after, store.dataVersion(), "仅 mtime 变化不能改变逻辑版本");
        } finally {
            db.close();
        }
    }

    @Test
    void jsonOnlyFallsBackInAutoMode(@TempDir Path dir) throws Exception {
        var db = factorDb(dir);
        try {
            var json = new PrecomputedFactorStore(db);   // JSON 写
            json.upsertFactorsBatch(List.of(new FactorRow("600519", D1, Map.of("RSI", 42.0), 1)));

            assertEquals(1, count(db, "precomputed_factors"));
            assertEquals(0, count(db, "precomputed_factors_v2"));

            var auto = new PrecomputedFactorStore(db);
            assertEquals(Map.of("RSI", 42.0), auto.getFactors("600519", D1));
        } finally {
            db.close();
        }
    }

    @Test
    void mixedTablesMergeWithV2Winning(@TempDir Path dir) throws Exception {
        var db = factorDb(dir);
        try {
            var json = new PrecomputedFactorStore(db);
            json.upsertFactorsBatch(List.of(
                new FactorRow("600519", D1, Map.of("RSI", 10.0), 1),
                new FactorRow("000001", D1, Map.of("RSI", 20.0), 1)));
            var v2 = new PrecomputedFactorStore(db,
                PrecomputedFactorStore.ReadMode.AUTO, PrecomputedFactorStore.WriteMode.V2);
            v2.upsertFactorsBatch(List.of(new FactorRow("600519", D1, Map.of("RSI", 99.0), 1)));

            var auto = new PrecomputedFactorStore(db);
            var all = auto.getAllFactorsForDate(D1);
            assertEquals(99.0, all.get("600519").get("RSI"), "v2 覆盖同 code 的旧行");
            assertEquals(20.0, all.get("000001").get("RSI"), "只有 JSON 的 code 仍然可见");
            assertEquals(99.0, auto.getFactors("600519", D1).get("RSI"));
        } finally {
            db.close();
        }
    }

    @Test
    void emptyV2MapDoesNotFallBackToJson(@TempDir Path dir) throws Exception {
        var db = factorDb(dir);
        try {
            var json = new PrecomputedFactorStore(db);
            json.upsertFactorsBatch(List.of(new FactorRow("600519", D1, Map.of("RSI", 42.0), 1)));
            var v2 = new PrecomputedFactorStore(db,
                PrecomputedFactorStore.ReadMode.AUTO, PrecomputedFactorStore.WriteMode.V2);
            v2.upsertFactorsBatch(List.of(new FactorRow("600519", D1, Map.of(), 0)));

            var auto = new PrecomputedFactorStore(db);
            assertEquals(Map.of(), auto.getFactors("600519", D1),
                "v2 行存在但为空 → 空 map 是结果，不能回落旧 JSON");
            assertEquals(Map.of(), auto.getAllFactorsForDate(D1).get("600519"));
        } finally {
            db.close();
        }
    }

    @Test
    void techUsesSameCodecAndModes(@TempDir Path dir) throws Exception {
        var db = factorDb(dir);
        try {
            var v2 = new PrecomputedFactorStore(db,
                PrecomputedFactorStore.ReadMode.AUTO, PrecomputedFactorStore.WriteMode.V2);
            v2.upsertTechBatch(List.of(new TechRow("600519", D1, "{\"ma20\":11.1,\"rsi14\":55.5}")));

            assertEquals(0, count(db, "tech_indicators"));
            assertEquals(1, count(db, "tech_indicators_v2"));

            var auto = new PrecomputedFactorStore(db);
            var tech = auto.getAllTechForDate(D1).get("600519");
            assertEquals(11.1, tech.get("ma20"), 0.0);
            assertEquals(55.5, tech.get("rsi14"), 0.0);
        } finally {
            db.close();
        }
    }

    @Test
    void latestAvailableDatesAndCountSpanBothTables(@TempDir Path dir) throws Exception {
        var db = factorDb(dir);
        try {
            var json = new PrecomputedFactorStore(db);
            json.upsertFactorsBatch(List.of(new FactorRow("600519", D1, Map.of("RSI", 1.0), 1)));
            var v2 = new PrecomputedFactorStore(db,
                PrecomputedFactorStore.ReadMode.AUTO, PrecomputedFactorStore.WriteMode.V2);
            v2.upsertFactorsBatch(List.of(new FactorRow("000001", D2, Map.of("RSI", 2.0), 1)));

            var auto = new PrecomputedFactorStore(db);
            assertEquals(D2, auto.latestAvailableDate().orElseThrow());
            assertEquals(List.of(D1, D2), auto.availableDates());
            assertEquals(2, auto.totalFactorCount(), "两表不同键各算 1 行");

            // 同 (code, as_of) 同时存在 → UNION 后只算 1 行
            json.upsertFactorsBatch(List.of(new FactorRow("000001", D2, Map.of("RSI", 3.0), 1)));
            assertEquals(2, auto.totalFactorCount());
        } finally {
            db.close();
        }
    }

    @Test
    void truncateClearsBothTablesButKeepsCatalog(@TempDir Path dir) throws Exception {
        var db = factorDb(dir);
        try {
            var both = new PrecomputedFactorStore(db,
                PrecomputedFactorStore.ReadMode.AUTO, PrecomputedFactorStore.WriteMode.BOTH);
            both.upsertFactorsBatch(List.of(new FactorRow("600519", D1, Map.of("RSI", 1.0), 1)));
            both.upsertTechBatch(List.of(new TechRow("600519", D1, "{\"ma20\":11.1}")));
            assertEquals(1, count(db, "precomputed_factors"));
            assertEquals(1, count(db, "precomputed_factors_v2"));

            both.truncateAll();
            assertEquals(0, count(db, "precomputed_factors"));
            assertEquals(0, count(db, "precomputed_factors_v2"));
            assertEquals(0, count(db, "tech_indicators"));
            assertEquals(0, count(db, "tech_indicators_v2"));
            assertTrue(count(db, "factor_key_catalog") > 0, "清数据不能清 catalog");

            both.upsertTechBatch(List.of(new TechRow("600519", D2, "{\"ma20\":12.0}")));
            both.truncateTech();
            assertEquals(0, count(db, "tech_indicators"));
            assertEquals(0, count(db, "tech_indicators_v2"));
        } finally {
            db.close();
        }
    }

    @Test
    void jsonReadModeIgnoresV2Rows(@TempDir Path dir) throws Exception {
        var db = factorDb(dir);
        try {
            var v2 = new PrecomputedFactorStore(db,
                PrecomputedFactorStore.ReadMode.AUTO, PrecomputedFactorStore.WriteMode.V2);
            v2.upsertFactorsBatch(List.of(new FactorRow("600519", D1, Map.of("RSI", 1.0), 1)));

            var jsonOnly = new PrecomputedFactorStore(db,
                PrecomputedFactorStore.ReadMode.JSON, PrecomputedFactorStore.WriteMode.JSON);
            assertEquals(Map.of(), jsonOnly.getFactors("600519", D1));
            assertEquals(0, jsonOnly.availableDates().size());
            assertTrue(jsonOnly.latestAvailableDate().isEmpty());
            assertEquals(0, jsonOnly.totalFactorCount());
        } finally {
            db.close();
        }
    }

    @Test
    void v2WritesAreIdempotent(@TempDir Path dir) throws Exception {
        var db = factorDb(dir);
        try {
            var v2 = new PrecomputedFactorStore(db,
                PrecomputedFactorStore.ReadMode.AUTO, PrecomputedFactorStore.WriteMode.V2);
            var row = new FactorRow("600519", D1, Map.of("RSI", 1.0), 1);
            v2.upsertFactorsBatch(List.of(row));
            v2.upsertFactorsBatch(List.of(row));
            assertEquals(1, count(db, "precomputed_factors_v2"));
            assertEquals(1.0, v2.getFactors("600519", D1).get("RSI"), 0.0);
        } finally {
            db.close();
        }
    }

    @Test
    void corruptedV2WithoutJsonFailsInsteadOfDroppingStock(@TempDir Path dir) throws Exception {
        var db = factorDb(dir);
        try {
            // 600519：JSON + v2（可回落）；000001：只有 v2（无回落）
            var both = new PrecomputedFactorStore(db,
                PrecomputedFactorStore.ReadMode.AUTO, PrecomputedFactorStore.WriteMode.BOTH);
            both.upsertFactorsBatch(List.of(new FactorRow("600519", D1, Map.of("RSI", 42.0), 1)));
            both.upsertTechBatch(List.of(new TechRow("600519", D1, "{\"ma20\":11.1}")));
            var v2Only = new PrecomputedFactorStore(db,
                PrecomputedFactorStore.ReadMode.AUTO, PrecomputedFactorStore.WriteMode.V2);
            v2Only.upsertFactorsBatch(List.of(new FactorRow("000001", D1, Map.of("RSI", 43.0), 1)));
            v2Only.upsertTechBatch(List.of(new TechRow("000001", D1, "{\"ma20\":12.2}")));
            // 损坏 000001（无 JSON 可回落）与 600519（有 JSON 可回落）的 v2 payload
            db.query("UPDATE precomputed_factors_v2 SET payload = :p").bind("p", new byte[]{1, 2, 3}).execute();
            db.query("UPDATE tech_indicators_v2 SET payload = :p").bind("p", new byte[]{1, 2, 3}).execute();

            var auto = new PrecomputedFactorStore(db);
            // 600519 有 JSON 行 → 回落；000001 没有 → 必须抛，不能静默少一只
            var ex = assertThrows(RuntimeException.class, () -> auto.getAllFactorsForDate(D1));
            assertTrue(String.valueOf(ex.getMessage()).contains("precomputed_factors_v2"),
                String.valueOf(ex.getMessage()));
            assertThrows(RuntimeException.class, () -> auto.getAllTechForDate(D1));
            assertThrows(RuntimeException.class, () -> auto.getFactors("000001", D1));
            assertEquals(Map.of("RSI", 42.0), auto.getFactors("600519", D1),
                "600519 有旧 JSON 行，解码失败应回落而不是报错");

            // 删掉没有 JSON 的 000001 v2 行后：600519 正常回落 JSON
            db.query("DELETE FROM precomputed_factors_v2 WHERE code = '000001'").execute();
            db.query("DELETE FROM tech_indicators_v2 WHERE code = '000001'").execute();
            assertEquals(Map.of("RSI", 42.0), auto.getAllFactorsForDate(D1).get("600519"));
        } finally {
            db.close();
        }
    }

    @Test
    void configKeysSelectModes() {
        var symbols = new com.jujin.freeway.ioc.symbol.SymbolSource() {
            @Override public String resolve(String key) { return null; }
            @Override public String resolve(String key, String def) {
                return switch (key) {
                    case "factor.store.read" -> "v2";
                    case "factor.store.write" -> "both";
                    default -> def;
                };
            }
            @Override public String expand(String key) { return key; }
            @Override public <T> T resolve(com.jujin.freeway.ioc.symbol.SymbolSpec<T> spec) {
                return spec.defaultValue();
            }
        };
        assertEquals(PrecomputedFactorStore.ReadMode.V2, PrecomputedFactorStore.readMode(symbols));
        assertEquals(PrecomputedFactorStore.WriteMode.BOTH, PrecomputedFactorStore.writeMode(symbols));

        var blank = new com.jujin.freeway.ioc.symbol.SymbolSource() {
            @Override public String resolve(String key) { return null; }
            @Override public String resolve(String key, String def) { return def; }
            @Override public String expand(String key) { return key; }
            @Override public <T> T resolve(com.jujin.freeway.ioc.symbol.SymbolSpec<T> spec) {
                return spec.defaultValue();
            }
        };
        assertEquals(PrecomputedFactorStore.ReadMode.AUTO, PrecomputedFactorStore.readMode(blank),
            "默认 auto");
        assertEquals(PrecomputedFactorStore.WriteMode.V2, PrecomputedFactorStore.writeMode(blank),
            "四库/迁移后布局默认写 v2（json 只留给旧库/回滚）");
    }

    /** 生产构造（无显式配置）默认写 v2：新写入不得再产生旧 JSON 行。 */
    @Test
    void defaultWriteModeIsV2OnMigratedLayout(@TempDir Path dir) {
        var symbols = new com.jujin.freeway.ioc.symbol.SymbolSource() {
            @Override public String resolve(String key) { return null; }
            @Override public String resolve(String key, String def) { return def; }
            @Override public String expand(String key) { return key; }
            @Override public <T> T resolve(com.jujin.freeway.ioc.symbol.SymbolSpec<T> spec) {
                return spec.defaultValue();
            }
        };
        try (var dbs = new PublicDatabases(symbols, dir)) {
            var store = new PrecomputedFactorStore(dbs, symbols);
            assertEquals(PrecomputedFactorStore.WriteMode.V2, store.writeMode(),
                "默认写模式必须是 v2（否则归档清理后的库会重新长回 JSON）");

            store.upsertFactorsBatch(List.of(new FactorRow("600519", D1, Map.of("RSI", 42.0), 1)));
            store.upsertTechBatch(List.of(new TechRow("600519", D1, "{\"ma20\":11.1}")));

            var db = dbs.db(StoragePaths.DB_FACTOR);
            assertEquals(0, count(db, "precomputed_factors"), "默认写路径不得产生 JSON 行");
            assertEquals(0, count(db, "tech_indicators"));
            assertEquals(1, count(db, "precomputed_factors_v2"));
            assertEquals(1, count(db, "tech_indicators_v2"));
            assertEquals(Map.of("RSI", 42.0), store.getFactors("600519", D1));
        }
    }

    /** 显式 json 仍可用（旧库/回滚），但只写旧表。 */
    @Test
    void explicitJsonStillWritesJson(@TempDir Path dir) throws Exception {
        var db = factorDb(dir);
        try {
            var json = new PrecomputedFactorStore(db,
                PrecomputedFactorStore.ReadMode.AUTO, PrecomputedFactorStore.WriteMode.JSON);
            json.upsertFactorsBatch(List.of(new FactorRow("600519", D1, Map.of("RSI", 1.0), 1)));
            assertEquals(1, count(db, "precomputed_factors"));
            assertEquals(0, count(db, "precomputed_factors_v2"));
        } finally {
            db.close();
        }
    }

    @Test
    void invalidValueIsRejectedNotDropped(@TempDir Path dir) throws Exception {
        var db = factorDb(dir);
        try {
            var v2 = new PrecomputedFactorStore(db,
                PrecomputedFactorStore.ReadMode.AUTO, PrecomputedFactorStore.WriteMode.V2);
            var bad = new java.util.LinkedHashMap<String, Double>();
            bad.put("RSI", 1.0);
            bad.put("BROKEN", Double.NaN);
            assertThrows(IllegalArgumentException.class,
                () -> v2.upsertFactorsBatch(List.of(new FactorRow("600519", D1, bad, 2))),
                "非有限值必须显式失败，不能静默丢因子");
        } finally {
            db.close();
        }
    }
}
