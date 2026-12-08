package com.jujin.agent.app.tools;

import com.jujin.agent.config.StoragePaths;
import com.jujin.agent.local.storage.db.PublicDatabases;
import com.jujin.freeway.db.Database;
import com.jujin.freeway.db.PoolConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 旧 5 库 → 四库：只在副本上迁移，行数一致，源文件逐字节不变。
 */
class FourDbMigrateTest {

    private static Database open(Path file) throws Exception {
        Files.createDirectories(file.getParent());
        return Database.create(PoolConfig.defaults(
            StoragePaths.sqliteUrl(file), StoragePaths.SQLITE_USER, ""));
    }

    @Test
    void migratesLegacyLayoutIntoTargetAndLeavesSourceUntouched(@TempDir Path tmp) throws Exception {
        Path source = tmp.resolve("old-root");
        Path target = tmp.resolve("new-root");
        Files.createDirectories(source);

        // ── 旧布局：quote + factor + fundamental/event/snapshot ──
        try (var db = open(source.resolve(StoragePaths.DB_QUOTE))) {
            PublicDatabases.migrate(db, StoragePaths.DB_QUOTE);
            db.execute("INSERT INTO bars (code, period, is_index, d, o, h, l, c, v, amt) "
                + "VALUES ('600519', 'D', 0, 19800, 10, 11, 9, 10.5, 100, 0.01)");
        }
        try (var db = open(source.resolve(StoragePaths.DB_FACTOR))) {
            PublicDatabases.migrate(db, StoragePaths.DB_FACTOR);
            db.execute("INSERT INTO precomputed_factors (code, as_of, factors_json, available_count) "
                + "VALUES ('600519', '2024-03-01', '{\"RSI\":55.5}', 1)");
        }
        try (var db = open(source.resolve(StoragePaths.LEGACY_DB_FUNDAMENTAL))) {
            PublicDatabases.migrate(db, StoragePaths.LEGACY_DB_FUNDAMENTAL);
            db.execute("INSERT INTO fin_data (code, report_date, revenue) "
                + "VALUES ('600519', '2024-03-31', 100.0)");
        }
        try (var db = open(source.resolve(StoragePaths.LEGACY_DB_EVENT))) {
            PublicDatabases.migrate(db, StoragePaths.LEGACY_DB_EVENT);
            db.execute("INSERT INTO news (code, as_of, id, payload) "
                + "VALUES ('600519', '2024-03-01', 'n1', '{}')");
            db.execute("INSERT INTO announcements (code, as_of, id, payload) "
                + "VALUES ('600519', '2024-03-02', 'a1', '{}')");
        }
        try (var db = open(source.resolve(StoragePaths.LEGACY_DB_SNAPSHOT))) {
            PublicDatabases.migrate(db, StoragePaths.LEGACY_DB_SNAPSHOT);
            db.execute("INSERT INTO valuation (code, as_of, payload) "
                + "VALUES ('600519', '2024-03-01', '{\"pe\":30}')");
            db.execute("INSERT INTO sector_snapshot (source, type, as_of, name, change_pct) "
                + "VALUES ('eastmoney', 'industry', '2024-03-01', '白酒', 1.5)");
        }

        var before = hashes(source);

        FourDbMigrate.run(source, target);

        // ── 目标布局 ──
        assertTrue(Files.exists(target.resolve(StoragePaths.DB_QUOTE)));
        assertTrue(Files.exists(target.resolve(StoragePaths.DB_FACTOR)));
        assertTrue(Files.exists(target.resolve(StoragePaths.DB_REFERENCE)));
        assertFalse(Files.exists(target.resolve(StoragePaths.LEGACY_DB_FUNDAMENTAL)));
        assertFalse(Files.exists(target.resolve(StoragePaths.LEGACY_DB_EVENT)));
        assertFalse(Files.exists(target.resolve(StoragePaths.LEGACY_DB_SNAPSHOT)));

        try (var db = open(target.resolve(StoragePaths.DB_REFERENCE))) {
            assertEquals(1, count(db, "fin_data"));
            assertEquals(1, count(db, "news"));
            assertEquals(1, count(db, "announcements"));
            assertEquals(1, count(db, "valuation"));
            assertEquals(1, count(db, "sector_snapshot"));
        }
        try (var db = open(target.resolve(StoragePaths.DB_QUOTE))) {
            assertEquals(1, count(db, "bars"), "quote.db 必须原样复制");
        }
        try (var db = open(target.resolve(StoragePaths.DB_FACTOR))) {
            assertEquals(1, count(db, "precomputed_factors"), "factor.db 必须原样复制");
        }

        // ── 源目录逐字节不变 ──
        assertEquals(before, hashes(source), "源库文件不得被迁移工具修改");
    }

    @Test
    void rejectsSamePathNonEmptyTargetAndMissingSource(@TempDir Path tmp) throws Exception {
        Path source = tmp.resolve("old");
        Files.createDirectories(source);
        try (var db = open(source.resolve(StoragePaths.DB_QUOTE))) {
            PublicDatabases.migrate(db, StoragePaths.DB_QUOTE);
            db.execute("INSERT INTO bars (code, period, is_index, d, o, h, l, c, v, amt) "
                + "VALUES ('600519', 'D', 0, 19800, 10, 11, 9, 10.5, 100, 0.01)");
        }
        Files.writeString(source.resolve(StoragePaths.LEGACY_DB_EVENT), "x");

        assertThrows(IllegalArgumentException.class,
            () -> FourDbMigrate.run(source, source), "源与目标相同必须拒绝");

        Path nonEmpty = tmp.resolve("non-empty");
        Files.createDirectories(nonEmpty);
        Files.writeString(nonEmpty.resolve("keep.txt"), "x");
        assertThrows(IllegalArgumentException.class,
            () -> FourDbMigrate.run(source, nonEmpty), "目标非空必须拒绝");
        assertTrue(Files.exists(nonEmpty.resolve("keep.txt")), "拒绝时不得动目标内容");

        Path noQuote = tmp.resolve("no-quote");
        Files.createDirectories(noQuote);
        assertThrows(IllegalArgumentException.class,
            () -> FourDbMigrate.run(noQuote, tmp.resolve("target2")));
    }

    private static long count(Database db, String table) {
        return db.query("SELECT COUNT(*) FROM " + table).one(Long.class).orElse(-1L);
    }

    /** 源目录所有文件的 sha256（按文件名排序），用于证明迁移只读。 */
    private static String hashes(Path dir) throws Exception {
        var sb = new StringBuilder();
        try (var list = Files.list(dir)) {
            for (Path p : list.sorted().toList()) {
                if (!Files.isRegularFile(p)) continue;
                if (p.getFileName().toString().startsWith(".")) continue;
                byte[] digest = MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(p));
                sb.append(p.getFileName()).append(':').append(HexFormat.of().formatHex(digest)).append('\n');
            }
        }
        return sb.toString();
    }
}
