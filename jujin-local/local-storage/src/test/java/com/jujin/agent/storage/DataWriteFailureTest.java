package com.jujin.agent.storage;

import com.jujin.agent.config.StoragePaths;
import com.jujin.agent.local.storage.db.AdjFactorStore;
import com.jujin.agent.local.storage.db.QuoteBars;
import com.jujin.agent.storage.port.FactorPoint;
import com.jujin.freeway.db.Database;
import com.jujin.freeway.db.PoolConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.math.BigDecimal;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 写失败 ≠ 写了 0 条。
 *
 * <p>存储层过去把写异常吞成返回 0；0 在采集链里的含义是“这一批都被去重/没有新数据”，
 * 于是磁盘满、库损坏都会被记成采集成功。写失败必须抛 {@link DataWriteException}，
 * 让采集/回填的失败路径生效。
 */
class DataWriteFailureTest {

    @TempDir
    Path tmp;

    private Database db() {
        return Database.create(PoolConfig.defaults(
            StoragePaths.sqliteUrl(tmp.resolve(StoragePaths.DB_QUOTE)),
            StoragePaths.SQLITE_USER, ""));
    }

    private static KLineBar bar(LocalDate d, double close) {
        return new KLineBar() {
            @Override public LocalDate date() { return d; }
            @Override public BigDecimal open() { return BigDecimal.valueOf(close); }
            @Override public BigDecimal high() { return BigDecimal.valueOf(close); }
            @Override public BigDecimal low() { return BigDecimal.valueOf(close); }
            @Override public BigDecimal close() { return BigDecimal.valueOf(close); }
            @Override public long volume() { return 1000; }
        };
    }

    @Test
    void barsWriteFailureThrowsInsteadOfReturningZero() {
        var db = db();
        var bars = new QuoteBars(db);      // 先跑建表迁移
        db.execute("DROP TABLE bars");     // 模拟库损坏/写入目标消失

        var ex = assertThrows(DataWriteException.class, () -> bars.upsert(
            List.of(bar(LocalDate.of(2026, 7, 1), 10)), "600519", Market.CN, "1d", false));
        assertTrue(ex.target().startsWith("bars:600519"), ex.target());
    }

    /**
     * 复权因子全量覆盖：DELETE + INSERT 同事务。插入阶段失败必须回滚（旧因子还在），
     * 并且缓存不能被替换成未落盘的新值（重启后就会退回 1.0 未复权）。
     */
    @Test
    void adjFactorReplaceFailureRollsBackAndKeepsOldCache() {
        var db = db();
        var qbars = new QuoteBars(db);
        var store = new AdjFactorStore(qbars);
        var d1 = LocalDate.of(2026, 7, 1);
        var d2 = LocalDate.of(2026, 8, 1);
        store.save("600519", Market.CN, List.of(new FactorPoint(d1, 1.5)));
        assertEquals(1.5, store.factorAt("600519", d1), 1e-9);

        db.execute("CREATE TRIGGER fail_adj BEFORE INSERT ON adj_factor "
            + "BEGIN SELECT RAISE(ABORT, 'disk full'); END");

        var ex = assertThrows(DataWriteException.class, () -> store.save("600519", Market.CN,
            List.of(new FactorPoint(d1, 2.5), new FactorPoint(d2, 2.6))));
        assertTrue(ex.target().startsWith("adj_factor:600519"), ex.target());

        // 缓存仍是旧值；重新从库里读（绕过缓存）也必须是旧因子 —— DELETE 被回滚了。
        assertEquals(1.5, store.factorAt("600519", d1), 1e-9);
        var fresh = new AdjFactorStore(new QuoteBars(db));
        var rows = fresh.points("600519");
        assertEquals(1, rows.size());
        assertEquals(1.5, rows.get(0).factor(), 1e-9);
    }

    @Test
    void successfulWriteStillReturnsWrittenCount() {
        var db = db();
        var bars = new QuoteBars(db);
        int written = bars.upsert(List.of(bar(LocalDate.of(2026, 7, 1), 10)),
            "600519", Market.CN, "1d", false);
        assertEquals(1, written);
        assertEquals(1, bars.count("600519", Market.CN, "1d", false));
    }
}
