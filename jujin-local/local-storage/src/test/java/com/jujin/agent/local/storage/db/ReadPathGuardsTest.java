package com.jujin.agent.local.storage.db;

import com.jujin.agent.config.StoragePaths;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.LocalDate;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import com.jujin.agent.storage.model.KlinePeriod;

/**
 * **读路径防呆** —— 这一组全部来自 2026-11-06/07 四个真实故障。
 *
 * <p>它们的共同点：**数据都在库里，但读不到，而且不报错**。
 * 迁移（二进制 → SQLite）最容易坏的就是读路径，而静默失败能骗过编译、单测和日志。
 */
class ReadPathGuardsTest {

    private static final class Symbols implements com.jujin.freeway.ioc.symbol.SymbolSource {
        @Override public String resolve(String name) { return null; }
        @Override public String resolve(String name, String def) { return def; }
        @Override public <T> T resolve(com.jujin.freeway.ioc.symbol.SymbolSpec<T> s) {
            return s.defaultValue();
        }
        @Override public String expand(String input) { return input; }
    }

    private static PublicDatabases dbs(Path dir) {
        return new PublicDatabases(new Symbols(), dir);
    }

    /** 坑 1：`earliestDate` 曾仍读旧 `.bin` 文件 → 恒空 → 预计算把全市场滤掉。 */
    @Test
    void earliestDateReadsDatabaseNotLegacyFile(@TempDir Path dir) {
        var db = dbs(dir);
        db.bootstrapAll();
        var bars = new QuoteBars(db);
        var store = new KlineStore(new AdjFactorStore(bars), bars);

        var day1 = LocalDate.of(2024, 1, 2);
        var day2 = LocalDate.of(2024, 1, 3);
        bars.upsert(List.of(
            new KlineStore.Bar(day1, new java.math.BigDecimal("10"),
                new java.math.BigDecimal("11"), new java.math.BigDecimal("9"),
                new java.math.BigDecimal("10.5"), 1000, new java.math.BigDecimal("10500")),
            new KlineStore.Bar(day2, new java.math.BigDecimal("10.5"),
                new java.math.BigDecimal("12"), new java.math.BigDecimal("10"),
                new java.math.BigDecimal("11"), 1200, new java.math.BigDecimal("13200"))),
            "600519", com.jujin.agent.storage.Market.CN, "D", false);

        assertEquals(2, store.count("600519", com.jujin.agent.storage.Market.CN,
            KlinePeriod.DAILY), "库里有 2 根");
        assertTrue(store.earliestDate("600519", com.jujin.agent.storage.Market.CN,
                KlinePeriod.DAILY).isPresent(),
            "earliestDate 必须走库；返回空会让预计算把全市场滤掉（实测过）");
        assertEquals(day1, store.earliestDate("600519", com.jujin.agent.storage.Market.CN,
            KlinePeriod.DAILY).orElseThrow());
    }

    /**
     * 坑 2+3：`MarketDailyStore` 少了 `QuoteBars` 时，曾经 NPE 被吞成"空 Map"，
     * 回测于是报"缺少快照数据"（而库里 588 万行都在）。现在必须**炸**。
     */
    @Test
    void dailyStoreWithoutBarsStoreFailsLoud(@TempDir Path dir) {
        var db = dbs(dir);
        db.bootstrapAll();
        var legacyOnly = new MarketDailyStore(db.db(com.jujin.agent.config.StoragePaths.DB_QUOTE));
        var ex = assertThrows(IllegalStateException.class,
            () -> legacyOnly.getDailyChunk(LocalDate.of(2025, 1, 2)));
        assertTrue(ex.getMessage().contains("QuoteBars"), ex.getMessage());
    }

    /** 正向：带 QuoteBars 的构造能读到「行情 + 每日宇宙」合成行。 */
    @Test
    void dailyStoreWithBarsStoreReadsDay(@TempDir Path dir) {
        var db = dbs(dir);
        db.bootstrapAll();
        var bars = new QuoteBars(db);
        var store = new MarketDailyStore(db.db(com.jujin.agent.config.StoragePaths.DB_QUOTE), bars);
        var d = LocalDate.of(2025, 1, 2);
        bars.upsert(List.of(new KlineStore.Bar(d, new java.math.BigDecimal("10"),
            new java.math.BigDecimal("11"), new java.math.BigDecimal("9"),
            new java.math.BigDecimal("10.5"), 1000, new java.math.BigDecimal("10500"))),
            "600519", com.jujin.agent.storage.Market.CN, "D", false);

        var chunk = store.getDailyChunk(d);
        assertTrue(chunk.isPresent(), "有行情就该读到快照（宇宙缺失时用默认标志）");
        assertTrue(chunk.get().containsKey("600519"));
        assertEquals(10.5, chunk.get().get("600519").closePrice(), 1e-9);
    }
}
