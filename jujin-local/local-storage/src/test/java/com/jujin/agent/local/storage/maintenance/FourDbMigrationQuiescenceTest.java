package com.jujin.agent.local.storage.maintenance;

import com.jujin.agent.config.StoragePaths;
import com.jujin.agent.local.storage.db.PublicDatabases;
import com.jujin.freeway.ioc.symbol.SymbolSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/** 四库迁移：源库仍有未 checkpoint 的 WAL 时默认拒绝（要求先停 app）。 */
class FourDbMigrationQuiescenceTest {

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
    void rejectsSourceWithUncheckpointedWal(@TempDir Path tmp) throws Exception {
        Path source = tmp.resolve("old");
        Files.createDirectories(source);
        try (var db = new PublicDatabases(symbols(), source)) {
            db.db(StoragePaths.DB_QUOTE);
        }
        // 模拟"app 仍在运行"的侧车文件（内容不重要，检查只看存在/非空）
        Files.writeString(source.resolve(StoragePaths.DB_QUOTE + "-wal"), "x");
        Files.writeString(source.resolve(StoragePaths.LEGACY_DB_EVENT), "x");

        var ex = assertThrows(IllegalStateException.class,
            () -> FourDbMigration.run(source, tmp.resolve("new")));
        assertTrue(ex.getMessage().contains("checkpoint"), ex.getMessage());
        assertFalse(Files.exists(tmp.resolve("new")), "拒绝时不得创建目标目录");
    }
}
