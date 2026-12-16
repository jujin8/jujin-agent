package com.jujin.agent.local.storage.db;

import com.jujin.agent.storage.DataReadException;
import com.jujin.agent.config.StoragePaths;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.LocalDate;

import static org.junit.jupiter.api.Assertions.*;

/**
 * **读失败要说出来** —— 与 {@link ReadPathGuardsTest} 同源，但这一组管的是语义：
 *
 * <p>存储层的 read 只有两种结果：**有数据** 或 **确实没有**（返回空）。
 * 第三种结果"读挂了"以前被吞成空集合，于是下游把
 * "库读不了" 当成 "这只票没有复权因子 / 这天没行情 / 这板块没数据"，
 * 静默算出一个看起来正常、其实口径全错的结论。
 *
 * <p>本组逐个钉住"读挂了必须抛 {@link DataReadException}"，并保留反例
 * （表在、只是没这天的数据 → 仍然返回空），防止把"空"也当成失败。
 */
class ReadFailureSignalsTest {

    private static final class Symbols implements com.jujin.freeway.ioc.symbol.SymbolSource {
        @Override public String resolve(String name) { return null; }
        @Override public String resolve(String name, String def) { return def; }
        @Override public <T> T resolve(com.jujin.freeway.ioc.symbol.SymbolSpec<T> s) {
            return s.defaultValue();
        }
        @Override public String expand(String input) { return input; }
    }

    private static PublicDatabases dbs(Path dir) {
        var dbs = new PublicDatabases(new Symbols(), dir);
        dbs.bootstrapAll();
        return dbs;
    }

    private static final LocalDate DAY = LocalDate.of(2025, 1, 2);

    /** 全市场横截面读失败 → 回测不能当成"这天没有行情"。 */
    @Test
    void queryDayFailureIsNotAnEmptyDay(@TempDir Path dir) {
        var dbs = dbs(dir);
        var bars = new QuoteBars(dbs);
        dbs.db(StoragePaths.DB_QUOTE).execute("DROP TABLE bars");

        var ex = assertThrows(DataReadException.class, () -> bars.queryDay(DAY));
        assertTrue(ex.target().startsWith("bars.day:"), ex.target());
    }

    /** 反例：表在、这天没行 —— 真的没有行情，必须是空 Map。 */
    @Test
    void queryDayWithNoRowsIsEmptyNotFailure(@TempDir Path dir) {
        var bars = new QuoteBars(dbs(dir));
        assertTrue(bars.queryDay(LocalDate.of(1990, 1, 2)).isEmpty());
    }

    /**
     * 载荷表（估值/两融/资金流/一致预期/新闻）读失败 → 不能变成
     * "这只票没有估值数据"（那会让因子缺值参与打分）。
     */
    @Test
    void payloadStoreReadFailureIsNotEmptiness(@TempDir Path dir) {
        var dbs = dbs(dir);
        var store = new PayloadStore(dbs);
        dbs.db(StoragePaths.DB_SNAPSHOT).execute("DROP TABLE valuation");

        assertThrows(DataReadException.class, () -> store.queryAsOf("valuation", "600519", DAY));
        assertThrows(DataReadException.class, () -> store.all("valuation", "600519"));
        assertThrows(DataReadException.class, () -> store.latest("valuation", "600519"));
    }

    /** 板块快照读失败 → 不能变成"该板块没数据"。 */
    @Test
    void sectorCacheReadFailureIsNotEmptiness(@TempDir Path dir) {
        var dbs = dbs(dir);
        var cache = new SectorCache(dbs);
        dbs.db(StoragePaths.DB_SNAPSHOT).execute("DROP TABLE sector_snapshot");

        assertThrows(DataReadException.class,
            () -> cache.query("eastmoney", "industry", null, null));
        assertThrows(DataReadException.class, () -> cache.latestDate("eastmoney", "industry"));
        // 签名读不出来必须拒绝比较：返回 "" 等于宣称"数据没变"
        assertThrows(DataReadException.class, cache::signature);
    }

    /** 反例：板块表空着 —— 真没数据，返回空而不是抛。 */
    @Test
    void sectorCacheWithNoRowsIsEmptyNotFailure(@TempDir Path dir) {
        var cache = new SectorCache(dbs(dir));
        assertTrue(cache.query("eastmoney", "industry", null, null).isEmpty());
        assertTrue(cache.distinctSources().isEmpty());
    }

    /** 板块快照写失败必须抛，不能日志后假装写成功。 */
    @Test
    void sectorCacheWriteFailureIsNotSilent(@TempDir Path dir) {
        var dbs = dbs(dir);
        var cache = new SectorCache(dbs);
        dbs.db(StoragePaths.DB_REFERENCE).execute("DROP TABLE sector_snapshot");

        var ex = assertThrows(com.jujin.agent.storage.DataWriteException.class,
            () -> cache.append("eastmoney", "industry", DAY,
                java.util.List.of(new com.jujin.agent.storage.model.SectorEntry(
                    "银行", 1.0, 10, "x"))));
        assertTrue(ex.target().startsWith("sector_snapshot:eastmoney"), ex.target());
    }
}
