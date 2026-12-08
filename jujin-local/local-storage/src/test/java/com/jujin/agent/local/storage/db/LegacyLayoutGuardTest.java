package com.jujin.agent.local.storage.db;

import com.jujin.agent.config.StoragePaths;
import com.jujin.freeway.ioc.symbol.SymbolSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.jujin.freeway.db.Database;
import com.jujin.freeway.db.PoolConfig;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/** 旧 5 库布局必须**启动失败**，绝不允许悄悄建一个空 reference.db。 */
class LegacyLayoutGuardTest {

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
    void legacyLayoutWithoutReferenceFailsFast(@TempDir Path dir) throws Exception {
        Files.writeString(dir.resolve(StoragePaths.LEGACY_DB_EVENT), "old");
        Files.writeString(dir.resolve(StoragePaths.LEGACY_DB_SNAPSHOT), "old");

        try (var dbs = new PublicDatabases(symbols(), dir)) {
            var ex = assertThrows(IllegalStateException.class, dbs::bootstrapAll);
            assertTrue(ex.getMessage().contains("旧 5 库布局"), ex.getMessage());
            assertTrue(ex.getMessage().contains("migrate-four-db.sh"), ex.getMessage());
            assertFalse(Files.exists(dir.resolve(StoragePaths.DB_REFERENCE)),
                "失败时不得创建空的 reference.db（那会让旧数据看起来不存在）");
        }
    }

    /** 容器已按 freeway.db.url 建出空壳 reference：数据层检查仍必须拒绝旧布局。 */
    @Test
    void emptyReferenceShellWithLegacyFilesStillFails(@TempDir Path dir) throws Exception {
        Files.writeString(dir.resolve(StoragePaths.LEGACY_DB_EVENT), "old");
        try (var db = Database.create(PoolConfig.defaults(
                StoragePaths.sqliteUrl(dir.resolve(StoragePaths.DB_REFERENCE)),
                StoragePaths.SQLITE_USER, ""))) {
            PublicDatabases.migrate(db, StoragePaths.DB_REFERENCE);   // 建表但零行
        }

        try (var dbs = new PublicDatabases(symbols(), dir)) {
            var ex = assertThrows(IllegalStateException.class, dbs::bootstrapAll);
            assertTrue(ex.getMessage().contains("migrate-four-db.sh"), ex.getMessage());
            assertTrue(ex.getMessage().contains("空") || ex.getMessage().contains("没有可用数据"),
                ex.getMessage());
        }
    }

    /** 已迁移（reference 有数据）+ 旧文件仍留着：允许启动。 */
    @Test
    void migratedReferenceWithLeftoverLegacyFilesBoots(@TempDir Path dir) throws Exception {
        Files.writeString(dir.resolve(StoragePaths.LEGACY_DB_EVENT), "old");
        try (var db = Database.create(PoolConfig.defaults(
                StoragePaths.sqliteUrl(dir.resolve(StoragePaths.DB_REFERENCE)),
                StoragePaths.SQLITE_USER, ""))) {
            PublicDatabases.migrate(db, StoragePaths.DB_REFERENCE);
            db.execute("INSERT INTO fin_data (code, report_date, revenue) "
                + "VALUES ('600519', '2024-03-31', 1.0)");
        }
        try (var dbs = new PublicDatabases(symbols(), dir)) {
            dbs.bootstrapAll();   // 不抛
        }
    }

    @Test
    void newLayoutBootsNormally(@TempDir Path dir) {
        try (var dbs = new PublicDatabases(symbols(), dir)) {
            dbs.bootstrapAll();
            assertTrue(Files.exists(dir.resolve(StoragePaths.DB_REFERENCE)));
        }
    }
}
