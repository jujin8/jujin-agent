package com.jujin.agent.local.storage.db;

import com.jujin.agent.config.StoragePaths;
import com.jujin.agent.storage.port.DataCoveragePort;
import com.jujin.agent.storage.port.DataCoveragePort.Dataset;
import com.jujin.freeway.db.Database;
import com.jujin.freeway.db.PoolConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 覆盖度端口的两个边界：**库还没建好** 与 **日期列类型不一致**。
 *
 * <p>前者必须返回"空覆盖"而不是抛：调用方（调度器的"数据变没变"判定、
 * agent 的"数据够不够"报告）据此决定要不要刷数据 —— 抛异常会让整轮调度失败。
 */
class PublicDataCoverageTest {

    /** 传的是**公开数据根**（库文件直接落在它下面），不是 home。 */
    private static DataCoveragePort coverage(Path dataDir) {
        var dbs = new PublicDatabases(symbols(), dataDir);
        return new PublicDataCoverage(dbs);
    }

    /** 空实现：测试只关心库文件与 SQL，不关心配置注入。 */
    private static com.jujin.freeway.ioc.symbol.SymbolSource symbols() {
        return new com.jujin.freeway.ioc.symbol.SymbolSource() {
            @Override public String resolve(String key) { return null; }
            @Override public String resolve(String key, String def) { return def; }
            @Override public String expand(String key) { return key; }
            @Override public <T> T resolve(com.jujin.freeway.ioc.symbol.SymbolSpec<T> spec) {
                return spec.defaultValue();
            }
        };
    }

    /** 五个库一个都没建时，任何数据集都返回"空覆盖"，不抛。 */
    @Test
    void emptyRoots_reportEmptyNotThrow(@TempDir Path home) {
        var port = coverage(home.resolve("data"));
        for (Dataset d : Dataset.values()) {
            var c = port.coverage(d);
            assertEquals(d, c.dataset());
            assertTrue(c.empty(), d + " 应为空");
            assertEquals(0, c.rows());
            assertEquals(0, c.codes());
            assertNull(c.latest(), d + " 无数据时不应编日期");
        }
    }

    /** bars.d 是 epoch day，其余库是 ISO 文本 —— 端口统一给 LocalDate。 */
    @Test
    void quoteTurnsEpochDayIntoLocalDate(@TempDir Path home) {
        var dataDir = home.resolve("data");
        try { java.nio.file.Files.createDirectories(dataDir); } catch (java.io.IOException e) { throw new RuntimeException(e); }
        var file = dataDir.resolve(StoragePaths.DB_QUOTE);
        var db = Database.create(PoolConfig.defaults(
            StoragePaths.sqliteUrl(file), StoragePaths.SQLITE_USER, ""));
        try {
            PublicDatabases.migrate(db, StoragePaths.DB_QUOTE);
            // 2026-11-06 的 epoch day
            long day = java.time.LocalDate.of(2026, 11, 6).toEpochDay();
            db.execute("INSERT INTO bars (code, period, is_index, d, o, h, l, c, v, amt) "
                + "VALUES ('600519', 'D', 0, " + day + ", 1,1,1,1, 100, 1)");
            // 指数行集不计数
            db.execute("INSERT INTO bars (code, period, is_index, d, o, h, l, c, v, amt) "
                + "VALUES ('000001', 'D', 1, " + day + ", 1,1,1,1, 100, 1)");
        } finally {
            db.close();
        }
        var c = coverage(dataDir).coverage(Dataset.QUOTE);
        assertEquals(1, c.rows(), "只数普通行集（指数那根不该算进来）");
        assertEquals(1, c.codes());
        assertEquals(java.time.LocalDate.of(2026, 11, 6), c.latest());
    }
}
