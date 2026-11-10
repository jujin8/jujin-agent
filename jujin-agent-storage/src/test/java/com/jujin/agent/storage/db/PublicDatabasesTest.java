package com.jujin.agent.storage.db;

import com.jujin.agent.storage.StoragePaths;
import com.jujin.freeway.ioc.symbol.SymbolSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 五个公开库的建表与隔离 —— 定稿结构的可执行版本。
 *
 * <p>三条纪律：
 * <ol>
 *   <li>**五个库都是独立的文件**（SQLite 一库一写锁 → 不同写入节奏不能同库）</li>
 *   <li>**表在第一次取库时就存在**（调用方不必自己建表，避免 schema 分散在业务里）</li>
 *   <li>**库名白名单**：拼错名字不能悄悄建出一个新库</li>
 * </ol>
 */
class PublicDatabasesTest {

    private static SymbolSource symbols() {
        return new SymbolSource() {
            @Override public String resolve(String key) { return null; }
            @Override public String resolve(String key, String def) { return def; }
            @Override public String expand(String key) { return key; }
            @Override public <T> T resolve(com.jujin.freeway.ioc.symbol.SymbolSpec<T> spec) {
                return spec.defaultValue();
            }
        };
    }

    @Test
    void fiveIndependentDatabases(@TempDir Path tmp) {
        try (var dbs = new PublicDatabases(symbols(), tmp)) {
            dbs.bootstrapAll();
            for (String name : StoragePaths.PUBLIC_DBS) {
                assertTrue(Files.exists(tmp.resolve(name)), "缺库文件: " + name);
            }
            assertEquals(5, StoragePaths.PUBLIC_DBS.size(), "公开库应为 5 个");
        }
    }

    @Test
    void tablesExistOnFirstAccess(@TempDir Path tmp) {
        try (var dbs = new PublicDatabases(symbols(), tmp)) {
            dbs.bootstrapAll();          // 第一次取库即建表
            assertEquals(List.of("adj_factor", "bars", "daily_universe", "market_context"),
                tables(tmp, StoragePaths.DB_QUOTE), "quote.db 表不符");

            assertEquals(List.of("fin_data"), tables(tmp, StoragePaths.DB_FUNDAMENTAL));

            assertEquals(List.of("precomputed_factors", "tech_indicators"),
                tables(tmp, StoragePaths.DB_FACTOR));

            assertEquals(List.of("announcements", "news"), tables(tmp, StoragePaths.DB_EVENT));

            assertEquals(List.of("consensus", "fundflow", "margin", "sector_heat",
                    "sector_snapshot", "valuation"),
                tables(tmp, StoragePaths.DB_SNAPSHOT));
        }
    }

    /** 横截面索引必须存在 —— 没有它按日查询会退化成全表扫。 */
    @Test
    void crossSectionIndexExists(@TempDir Path tmp) {
        try (var dbs = new PublicDatabases(symbols(), tmp)) {
            dbs.db(StoragePaths.DB_QUOTE);
            assertTrue(indexNames(tmp.resolve(StoragePaths.DB_QUOTE)).contains("idx_bars_d"),
                "缺 (d,code) 索引 → 回测按日取全市场会全表扫");
        }
    }

    /** 迁移记录落库（`_migrations` 是唯一 DDL 版本机制）。 */
    @Test
    void migrationsRecorded(@TempDir Path tmp) {
        try (var dbs = new PublicDatabases(symbols(), tmp)) {
            dbs.bootstrapAll();
            for (String name : StoragePaths.PUBLIC_DBS) {
                // 公开库用**独立账本** `_migrations_public`：freeway 主库的 `_migrations`
                // 走 `db/migration/` 路径校验，共用会互相判"文件缺失"（启动失败过）
                assertTrue(allTables(tmp, name).contains("_migrations_public"),
                    name + " 缺 _migrations_public —— DDL 版本无处记录");
            }
        }
    }

    /** 幂等：再来一次不重复建、不报错。 */
    @Test
    void bootstrapIsIdempotent(@TempDir Path tmp) {
        try (var dbs = new PublicDatabases(symbols(), tmp)) {
            dbs.bootstrapAll();
            int before = tables(tmp, StoragePaths.DB_QUOTE).size();
            dbs.bootstrapAll();
            assertEquals(before, tables(tmp, StoragePaths.DB_QUOTE).size());
        }
    }

    /** 白名单：拼错库名必须立刻失败，不能悄悄建新库。 */
    @Test
    void unknownDatabaseIsRejected(@TempDir Path tmp) {
        try (var dbs = new PublicDatabases(symbols(), tmp)) {
            assertThrows(IllegalArgumentException.class, () -> dbs.db("markset.db"));
            assertFalse(Files.exists(tmp.resolve("markset.db")));
        }
    }

    /** 业务口径版本走 app_meta，与 DDL 版本分开。 */
    @Test
    void caliberIsSeparateFromSchemaVersion(@TempDir Path tmp) {
        try (var dbs = new PublicDatabases(symbols(), tmp)) {
            assertNull(dbs.caliber(StoragePaths.DB_FACTOR, "caliber:factors"));
            dbs.putCaliber(StoragePaths.DB_FACTOR, "caliber:factors", "v2");
            assertEquals("v2", dbs.caliber(StoragePaths.DB_FACTOR, "caliber:factors"));
        }
    }

    // ── helpers ─────────────────────────────────────────────

    /** 业务表（排除 sqlite 内部表与框架的 _migrations）。 */
    private static List<String> tables(Path dir, String dbName) {
        return query(dir.resolve(dbName),
            "SELECT name FROM sqlite_master WHERE type='table' "
                + "AND name NOT LIKE 'sqlite_%' AND name <> '_migrations' "
                + "AND name <> '_migrations_public'")
            .stream().sorted().toList();
    }

    /** 含框架表的全量清单（验证 _migrations 落库用）。 */
    private static List<String> allTables(Path dir, String dbName) {
        return query(dir.resolve(dbName),
            "SELECT name FROM sqlite_master WHERE type='table' AND name NOT LIKE 'sqlite_%'");
    }

    private static List<String> indexNames(Path file) {
        return query(file, "SELECT name FROM sqlite_master WHERE type='index'");
    }

    private static List<String> query(Path file, String sql) {
        try (var conn = java.sql.DriverManager.getConnection(
                StoragePaths.SQLITE_URL_PREFIX + file);
             var st = conn.createStatement();
             var rs = st.executeQuery(sql)) {
            var out = new java.util.ArrayList<String>();
            while (rs.next()) out.add(rs.getString(1));
            return out;
        } catch (Exception e) {
            throw new IllegalStateException("查询失败 " + file + ": " + e.getMessage(), e);
        }
    }
}
