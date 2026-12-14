package com.jujin.agent.storage;

import com.jujin.agent.config.StoragePaths;
import com.jujin.agent.local.storage.db.QuoteBars;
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
