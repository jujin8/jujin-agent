package com.jujin.agent.storage;

import com.jujin.agent.config.StoragePaths;

import com.jujin.agent.local.storage.db.PrecomputedFactorStore;
import com.jujin.agent.local.storage.db.PublicDatabases;
import com.jujin.agent.local.storage.db.QuoteBars;
import com.jujin.freeway.db.Database;
import com.jujin.freeway.db.PoolConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.LocalDate;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 读失败 ≠ 没有数据。
 *
 * <p>这条区分是数据层最重要的一条语义：存储层过去把所有读异常吞成空集合，下游
 * 于是把"读失败"当成"这只票没有复权因子 / 这天没有因子"，静默产出错误结果
 * （最典型：复权因子读失败 → 按未复权价算，价格口径全错却不报错）。
 */
class DataReadFailureTest {

    @TempDir
    Path tmp;

    /** 库存在但没有建表 → 读必然失败（模拟 schema 缺失/库损坏）。 */
    private Database emptyDb() {
        return Database.create(PoolConfig.defaults(
            StoragePaths.sqliteUrl(tmp.resolve(StoragePaths.DB_QUOTE)),
            StoragePaths.SQLITE_USER, ""));
    }

    @Test
    void adjFactorReadFailureIsNotEmptiness() {
        // QuoteBars(raw) 会先跑建表迁移（建表权唯一），所以这里先建好再拆表来模拟读失败
        var db = emptyDb();
        var bars = new QuoteBars(db);
        db.execute("DROP TABLE adj_factor");

        var ex = assertThrows(DataReadException.class,
            () -> bars.adjFactors("600519"), "读失败不能被当成'没有复权因子'");
        assertTrue(ex.target().startsWith("adj_factor:"), ex.target());
    }

    @Test
    void precomputedReadFailureIsNotEmptiness() {
        var store = new PrecomputedFactorStore(emptyDb());
        var day = LocalDate.of(2026, 11, 6);

        assertThrows(DataReadException.class, () -> store.getAllFactorsForDate(day));
        assertThrows(DataReadException.class, () -> store.getAllTechForDate(day));
        assertThrows(DataReadException.class, () -> store.getFactors("600519", day));
    }

    @Test
    void finDataReadFailureIsNotEmptiness() {
        var db = emptyDb();
        PublicDatabases.migrate(db, StoragePaths.DB_REFERENCE);
        var store = new com.jujin.agent.local.storage.db.FinDataStore(db);
        db.execute("DROP TABLE fin_data");
        var day = LocalDate.of(2026, 11, 6);

        assertThrows(DataReadException.class,
            () -> store.queryHistory("600519", day, 90, 4));
        assertThrows(DataReadException.class, () -> store.query("600519", day));
        assertThrows(DataReadException.class, () -> store.earliestDate("600519"));
        assertThrows(DataReadException.class, () -> store.latestDate("600519", day));
        assertThrows(DataReadException.class, () -> store.count("600519"));
    }

    /** 反例：表在、但没有这一天 —— 这才是真正的"没有数据"，必须返回空。 */
    @Test
    void missingRowStillReturnsEmpty() {
        var db = emptyDb();
        PublicDatabases.migrate(db, StoragePaths.DB_FACTOR);
        var store = new PrecomputedFactorStore(db);

        assertTrue(store.getAllFactorsForDate(LocalDate.of(1990, 1, 2)).isEmpty());
        assertTrue(store.getAllTechForDate(LocalDate.of(1990, 1, 2)).isEmpty());
    }
}
