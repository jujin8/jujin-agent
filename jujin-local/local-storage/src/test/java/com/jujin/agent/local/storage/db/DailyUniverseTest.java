package com.jujin.agent.local.storage.db;

import com.jujin.agent.storage.KLineBar;
import com.jujin.agent.storage.Market;
import com.jujin.agent.config.StoragePaths;
import com.jujin.agent.storage.port.SnapshotRow;
import com.jujin.freeway.db.Database;
import com.jujin.freeway.db.PoolConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 每日宇宙视图 = **`bars`（价格）+ `daily_universe`（标记）**。
 *
 * <p>2026-11-06 之前，两者被压进 `daily_chunk` 的一个 BLOB 里 —— 价格因此在
 * `bars` 与 `daily_chunk` 各存一份。现在价格只有一份，标记单独一张表。
 *
 * <p>验收四条：
 * <ol>
 *   <li>**没行情 → empty**（不冒充"空行情"，否则回测会以为当天全市场停牌）</li>
 *   <li>**有行情没标记 → 行存在**，标记取默认（"标记缺失"≠"没行情"）</li>
 *   <li>有标记 → 与 bars 合并后逐字段正确</li>
 *   <li>矩阵与 Map 视图一致</li>
 * </ol>
 */
class DailyUniverseTest {

    private static final LocalDate D = LocalDate.of(2026, 11, 5);

    private static Database db(Path dir) {
        Path file = dir.resolve(StoragePaths.DB_QUOTE);
        try { Files.createDirectories(file.getParent()); } catch (Exception ignored) { }
        var db = Database.create(PoolConfig.defaults(
            StoragePaths.sqliteUrl(file), StoragePaths.SQLITE_USER, ""));
        PublicDatabases.migrate(db, StoragePaths.DB_QUOTE);
        return db;
    }

    private static KLineBar bar(LocalDate d, double close, long volume, double amount) {
        return new KlineStore.Bar(d, BigDecimal.valueOf(close), BigDecimal.valueOf(close + 1),
            BigDecimal.valueOf(close - 1), BigDecimal.valueOf(close), volume,
            BigDecimal.valueOf(amount));
    }

    /** 没有行情 → empty（不能返回 of(空 Map)）。 */
    @Test
    void noBarsMeansEmptyNotFakeEmptyMarket(@TempDir Path dir) {
        var db = db(dir);
        try {
            var store = new MarketDailyStore(db, new QuoteBars(db));
            assertTrue(store.getDailyChunk(D).isEmpty(), "没行情必须 empty");
            assertTrue(store.getDailyChunkMatrix(D).isEmpty());
        } finally { db.close(); }
    }

    /** 有行情、没标记 → 行存在，标记走默认（tradeable=true）。 */
    @Test
    void barsWithoutFlagsStillVisible(@TempDir Path dir) {
        var db = db(dir);
        try {
            var bars = new QuoteBars(db);
            bars.upsert(List.of(bar(D, 10.0, 1000, 1e6)), "600519", Market.CN, "D", false);
            var store = new MarketDailyStore(db, bars);

            var day = store.getDailyChunk(D).orElseThrow();
            assertEquals(1, day.size(), "有行情就必须出现");
            var row = day.get("600519");
            assertEquals(10.0, row.closePrice(), 1e-9);
            assertTrue(row.tradeable(), "没有标记时默认可交易");
            assertFalse(row.isSt());
        } finally { db.close(); }
    }

    /** 标记写入后与行情合并，逐字段正确。 */
    @Test
    void flagsMergeWithBars(@TempDir Path dir) {
        var db = db(dir);
        try {
            var bars = new QuoteBars(db);
            bars.upsert(List.of(bar(D, 20.0, 5000, 2e7)), "000001", Market.CN, "D", false);
            var store = new MarketDailyStore(db, bars);

            store.upsertDailyChunk(D, List.of(
                new SnapshotRow("000001", D, true, false, true,
                    20.0, 20.0, 21.0, 19.0, 5000L, 2e7)));

            var row = store.getDailyChunk(D).orElseThrow().get("000001");
            assertTrue(row.isSt(), "ST 标记必须来自 daily_universe");
            assertFalse(row.tradeable());
            assertTrue(row.liquid());
            assertEquals(20.0, row.closePrice(), 1e-9, "价格必须来自 bars");
        } finally { db.close(); }
    }

    /** 矩阵与 Map 视图必须一致（回测用矩阵，诊断用 Map）。 */
    @Test
    void matrixMatchesMapView(@TempDir Path dir) {
        var db = db(dir);
        try {
            var bars = new QuoteBars(db);
            bars.upsert(List.of(bar(D, 30.0, 8000, 3e7)), "600000", Market.CN, "D", false);
            var store = new MarketDailyStore(db, bars);
            store.upsertDailyChunk(D, List.of(new SnapshotRow("600000", D, false, true, true,
                30.0, 30.0, 31.0, 29.0, 8000L, 3e7)));

            var m = store.getDailyChunkMatrix(D).orElseThrow();
            assertEquals(1, m.codes().length);
            assertEquals("600000", m.codes()[0]);
            assertEquals(30.0, m.close()[0], 1e-9);
            assertEquals(8000L, m.volume()[0]);
            assertEquals(0b110, m.flags()[0] & 0b111, "tradeable|liquid 两位都必须置上");
        } finally { db.close(); }
    }

    /** 范围读取：非交易日跳过，不冒充。 */
    @Test
    void rangeSkipsNonTradingDays(@TempDir Path dir) {
        var db = db(dir);
        try {
            var bars = new QuoteBars(db);
            LocalDate sat = LocalDate.of(2026, 11, 7);
            bars.upsert(List.of(bar(sat, 10.0, 100, 1e5)), "600519", Market.CN, "D", false);
            var store = new MarketDailyStore(db, bars);
            var all = store.getAllChunkMatrices(D, sat);
            assertTrue(all.isEmpty(), "周末不该出现在回测矩阵里");
        } finally { db.close(); }
    }
}
