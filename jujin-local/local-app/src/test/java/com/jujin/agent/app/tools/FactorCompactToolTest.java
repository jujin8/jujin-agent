package com.jujin.agent.app.tools;

import com.jujin.agent.quant.factor.Factor;
import com.jujin.agent.config.StoragePaths;
import com.jujin.agent.local.storage.db.FactorKeyCatalog;
import com.jujin.agent.local.storage.db.PrecomputedFactorStore;
import com.jujin.agent.local.storage.db.PublicDatabases;
import com.jujin.agent.storage.port.FactorRow;
import com.jujin.agent.storage.port.TechRow;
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

import static org.junit.jupiter.api.Assertions.*;

/** 迁移工具：临时库上重建 v2 后行数/样本值一致，旧 JSON 表不被改写。 */
class FactorCompactToolTest {

    @Test
    void rebuildsV2AndVerifiesAgainstJson(@TempDir Path dir) throws Exception {
        var file = dir.resolve("factor.db");
        var asOf = LocalDate.of(2024, 6, 3);

        try (var db = Database.create(PoolConfig.defaults(
                StoragePaths.sqliteUrl(file), StoragePaths.SQLITE_USER, ""))) {
            PublicDatabases.migrate(db, StoragePaths.DB_FACTOR);
            var json = new PrecomputedFactorStore(db);   // 默认 JSON 写
            json.upsertFactorsBatch(List.of(
                new FactorRow("600519", asOf, Map.of("RSI", 55.123456, "MOMENTUM", -0.3), 2),
                new FactorRow("000001", asOf, Map.of("VALUE", 12.5), 1)));
            json.upsertTechBatch(List.of(
                new TechRow("600519", asOf, "{\"ma20\":11.1,\"rsi14\":55.5}"),
                new TechRow("000001", asOf, "{\"ma20\":8.8}")));
        }

        FactorCompactTool.run(file, /*verify=*/ true, 100);

        try (var db = Database.create(PoolConfig.defaults(
                StoragePaths.sqliteUrl(file), StoragePaths.SQLITE_USER, ""))) {
            assertEquals(2, count(db, "precomputed_factors"), "旧 JSON 行必须原样保留");
            assertEquals(2, count(db, "precomputed_factors_v2"), "每行都要有 v2 对应");
            assertEquals(2, count(db, "tech_indicators"));
            assertEquals(2, count(db, "tech_indicators_v2"));

            var auto = new PrecomputedFactorStore(db);   // AUTO 读 → v2
            var factors = auto.getFactors("600519", asOf);
            assertEquals(55.123456, factors.get("RSI"), 0.0);
            assertEquals(-0.3, factors.get("MOMENTUM"), 0.0);
            assertEquals(Map.of("VALUE", 12.5), auto.getFactors("000001", asOf));

            var tech = auto.getAllTechForDate(asOf).get("600519");
            assertEquals(11.1, tech.get("ma20"), 0.0);
            assertEquals(55.5, tech.get("rsi14"), 0.0);

            var catalog = new FactorKeyCatalog(db, FactorKeyCatalog.KIND_FACTOR);
            for (Factor f : Factor.values()) {
                assertNotNull(catalog.nameToId().get(f.name()), "catalog 应预置 Factor." + f.name());
            }
            assertNotNull(catalog.nameToId().get("RSI"), "未知名称应追加进 catalog");
        }
    }

    @Test
    void verifyComparesAtStoragePrecision(@TempDir Path dir) throws Exception {
        var file = dir.resolve("factor.db");
        var asOf = LocalDate.of(2024, 6, 5);
        try (var db = Database.create(PoolConfig.defaults(
                StoragePaths.sqliteUrl(file), StoragePaths.SQLITE_USER, ""))) {
            PublicDatabases.migrate(db, StoragePaths.DB_FACTOR);
            new PrecomputedFactorStore(db)
                .upsertTechBatch(List.of(new TechRow("000001", asOf,
                    "{\"rsi14\":32.01970443349755,\"ma20\":11.1}")));
        }
        // 旧 JSON 是十多位小数，v2 只存 6 位；校验必须按存储精度比，不能判成不一致
        FactorCompactTool.run(file, true, 100);

        try (var db = Database.create(PoolConfig.defaults(
                StoragePaths.sqliteUrl(file), StoragePaths.SQLITE_USER, ""))) {
            var tech = new PrecomputedFactorStore(db).getAllTechForDate(asOf).get("000001");
            assertEquals(32.019704, tech.get("rsi14"), 1e-6);
        }
    }

    @Test
    void verifyFailsOnJsonOnlyRows(@TempDir Path dir) throws Exception {
        var file = dir.resolve("factor.db");
        var asOf = LocalDate.of(2024, 6, 6);
        try (var db = Database.create(PoolConfig.defaults(
                StoragePaths.sqliteUrl(file), StoragePaths.SQLITE_USER, ""))) {
            PublicDatabases.migrate(db, StoragePaths.DB_FACTOR);
            new PrecomputedFactorStore(db)
                .upsertFactorsBatch(List.of(new FactorRow("600519", asOf, Map.of("RSI", 1.0), 1)));
        }
        FactorCompactTool.run(file, true, 100);   // 先正常 compact

        // 再塞一行"只存在于旧 JSON"的数据：JOIN 校验发现不了，集合断言必须失败
        try (var db = Database.create(PoolConfig.defaults(
                StoragePaths.sqliteUrl(file), StoragePaths.SQLITE_USER, ""))) {
            new PrecomputedFactorStore(db)
                .upsertFactorsBatch(List.of(new FactorRow("000001", asOf, Map.of("RSI", 2.0), 1)));
        }
        var ex = assertThrows(RuntimeException.class,
            () -> FactorCompactTool.run(file, true, 100, false, true));   // skipCompact + verify
        assertTrue(String.valueOf(ex.getMessage()).contains("集合不一致"), String.valueOf(ex.getMessage()));
    }

    @Test
    void purgeJsonWithVacuumKeepsV2AndShrinksFile(@TempDir Path dir) throws Exception {
        var file = dir.resolve("factor.db");
        var asOf = LocalDate.of(2025, 6, 3);
        try (var db = Database.create(PoolConfig.defaults(
                StoragePaths.sqliteUrl(file), StoragePaths.SQLITE_USER, ""))) {
            PublicDatabases.migrate(db, StoragePaths.DB_FACTOR);
            var both = new PrecomputedFactorStore(db,
                PrecomputedFactorStore.ReadMode.AUTO, PrecomputedFactorStore.WriteMode.BOTH);
            var factors = new ArrayList<FactorRow>();
            var tech = new ArrayList<TechRow>();
            for (int i = 0; i < 200; i++) {
                factors.add(new FactorRow("60" + String.format("%04d", i), asOf,
                    Map.of("RSI", 50.0 + i, "MOMENTUM", 0.1), 2));
                tech.add(new TechRow("60" + String.format("%04d", i), asOf, "{\"ma20\":11.1}"));
            }
            both.upsertFactorsBatch(factors);
            both.upsertTechBatch(tech);
        }
        long before = Files.size(file);

        FactorCompactTool.run(file, true, 100, /*purgeJson=*/ true,
            /*skipCompact=*/ false, /*vacuum=*/ true);

        try (var db = Database.create(PoolConfig.defaults(
                StoragePaths.sqliteUrl(file), StoragePaths.SQLITE_USER, ""))) {
            assertEquals(0, count(db, "precomputed_factors"), "活动旧 JSON 应清理");
            assertEquals(0, count(db, "tech_indicators"));
            assertEquals(200, count(db, "precomputed_factors_v2"));
            assertEquals(200, count(db, "tech_indicators_v2"));
            var store = new PrecomputedFactorStore(db);
            assertEquals(50.0, store.getFactors("600000", asOf).get("RSI"), 0.0,
                "AUTO 读必须仍然正常");
        }
        assertTrue(Files.size(file) <= before, "VACUUM 后文件不应变大");
    }

    @Test
    void toolIsIdempotent(@TempDir Path dir) throws Exception {
        var file = dir.resolve("factor.db");
        var asOf = LocalDate.of(2024, 6, 4);
        try (var db = Database.create(PoolConfig.defaults(
                StoragePaths.sqliteUrl(file), StoragePaths.SQLITE_USER, ""))) {
            PublicDatabases.migrate(db, StoragePaths.DB_FACTOR);
            new PrecomputedFactorStore(db)
                .upsertFactorsBatch(List.of(new FactorRow("600519", asOf, Map.of("RSI", 1.0), 1)));
        }

        FactorCompactTool.run(file, true, 100);
        FactorCompactTool.run(file, true, 100);

        try (var db = Database.create(PoolConfig.defaults(
                StoragePaths.sqliteUrl(file), StoragePaths.SQLITE_USER, ""))) {
            assertEquals(1, count(db, "precomputed_factors_v2"), "重跑不得新增行");
            assertEquals(1, count(db, "precomputed_factors"), "旧表也不得变化");
        }
    }

    private static long count(Database db, String table) {
        return db.query("SELECT COUNT(*) FROM " + table).one(Long.class).orElse(-1L);
    }
}
