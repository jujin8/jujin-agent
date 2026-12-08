package com.jujin.agent.local.storage.db;

import com.jujin.agent.config.StoragePaths;

import com.jujin.agent.storage.port.SnapshotRow;
import com.jujin.freeway.db.Database;
import com.jujin.freeway.db.PoolConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.nio.file.Files;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import com.jujin.agent.storage.port.MarketContextRow;

class MarketDailyStoreTest {

    private static final LocalDate D = LocalDate.of(2024, 6, 3);

    @Test
    void chunkCodec_roundTrip() {
        var rows = List.of(
            new SnapshotRow("600519", D, false, true, true, 1600.5, 1590.0, 1610.2, 1585.1, 2_000_000L, 3.2e9),
            new SnapshotRow("000001", D, true, false, false, 0, 0, 0, 0, 0L, 0),
            new SnapshotRow("300750", D, false, true, false, 88.88, 87.0, 90.01, 86.5, 1L, 123.45)
        );
        var decoded = MarketDailyStore.decode(D, MarketDailyStore.encode(D, rows));

        assertEquals(3, decoded.size());
        assertEquals(1600.5, decoded.get("600519").closePrice(), 1e-9);
        assertEquals(2_000_000L, decoded.get("600519").volume());
        assertTrue(decoded.get("000001").isSt());
        assertFalse(decoded.get("000001").tradeable());
        assertEquals(90.01, decoded.get("300750").highPrice(), 1e-9);
        assertEquals(123.45, decoded.get("300750").amount(), 1e-9);
        assertEquals(D, decoded.get("600519").asOf());
    }

    @Test
    void chunkCodec_tamperedPayload_rejected() {
        var rows = List.of(new SnapshotRow("600519", D, false, true, true, 1, 2, 3, 4, 5L, 6));
        byte[] payload = MarketDailyStore.encode(D, rows);
        payload[payload.length - 5] ^= 0x01;  // 破坏数据区
        // 契约（2026-11 起）：解码失败返回 null（"有数据但坏了"），不再折成空集合——
        // 空集合表示"这天确实没有股票"，两者混同会让损坏日被当成正常空行情永久静默。
        assertNull(MarketDailyStore.decode(D, payload));
    }

    @Test
    void chunkCodec_matrixRoundTrip() {
        var rows = List.of(
            new SnapshotRow("600519", D, false, true, true, 1600.5, 1590.0, 1610.2, 1585.1, 2_000_000L, 3.2e9),
            new SnapshotRow("000001", D, true, false, false, 0, 0, 0, 0, 0L, 0),
            new SnapshotRow("300750", D, false, true, false, 88.88, 87.0, 90.01, 86.5, 1L, 123.45));
        var matrix = MarketDailyStore.decodeMatrix(D, MarketDailyStore.encode(D, rows));

        assertEquals(3, matrix.size());
        assertEquals(D, matrix.asOf());
        assertEquals(1600.5, matrix.get("600519").closePrice(), 1e-9);
        assertEquals(2_000_000L, matrix.get("600519").volume());
        assertTrue(matrix.get("000001").isSt());
        assertEquals(123.45, matrix.get("300750").amount(), 1e-9);
        assertEquals(90.01, matrix.get("300750").highPrice(), 1e-9);
        assertNull(matrix.get("999999"));
        assertEquals(-2, matrix.indexOf("000002"));
        // 矩阵字段与 Map 形态解码一致
        var decoded = MarketDailyStore.decode(D, MarketDailyStore.encode(D, rows));
        assertEquals(decoded.size(), matrix.size());
        assertEquals(decoded.get("600519").volume(), matrix.get("600519").volume());
    }

    @Test
    void chunkCodec_matrixTamperedPayload_rejected() {
        var rows = List.of(new SnapshotRow("600519", D, false, true, true, 1, 2, 3, 4, 5L, 6));
        byte[] payload = MarketDailyStore.encode(D, rows);
        payload[payload.length - 5] ^= 0x01;
        // 同 chunkCodec_tamperedPayload_rejected：损坏返回 null，不返回空矩阵
        // （空矩阵在回测里意味着"这天全市场停牌"，会把损坏伪装成行情事实）。
        assertNull(MarketDailyStore.decodeMatrix(D, payload));
    }

    @Test
    void upsertAndReadChunk(@TempDir Path tempDir) throws Exception {
        Files.createDirectories(tempDir.resolve("db1").resolve("store"));
        var db = Database.create(PoolConfig.defaults(
            com.jujin.agent.config.StoragePaths.sqliteUrl(
                tempDir.resolve("db1").resolve("store").resolve("market.db")),
            com.jujin.agent.config.StoragePaths.SQLITE_USER, ""));
        PublicDatabases.migrate(db, StoragePaths.DB_QUOTE);
        // 价格真身在 bars（2026-11-06 起）；daily_universe 只存标记
        var bars = new QuoteBars(db);
        bars.upsert(List.of(new KlineStore.Bar(D, java.math.BigDecimal.valueOf(1590.0),
                java.math.BigDecimal.valueOf(1610.2), java.math.BigDecimal.valueOf(1585.1),
                java.math.BigDecimal.valueOf(1600.5), 2_000_000L,
                java.math.BigDecimal.valueOf(3.2e9))),
            "600519", com.jujin.agent.storage.Market.CN, "D", false);
        bars.upsert(List.of(new KlineStore.Bar(D, java.math.BigDecimal.ONE,
                java.math.BigDecimal.ONE, java.math.BigDecimal.ONE, java.math.BigDecimal.ONE,
                0L, java.math.BigDecimal.ZERO)),
            "000001", com.jujin.agent.storage.Market.CN, "D", false);
        var store = new MarketDailyStore(db, bars);

        // 标记表本身是空的 —— 但行情已经有一只（bars 决定行的存在）
        assertFalse(store.getDailyChunk(D).orElseThrow().isEmpty());

        var rows = List.of(
            new SnapshotRow("600519", D, false, true, true, 1600.5, 1590.0, 1610.2, 1585.1, 2_000_000L, 3.2e9),
            new SnapshotRow("000001", D, true, false, false, 0, 0, 0, 0, 0L, 0));
        store.upsertDailyChunk(D, rows);

        var read = store.getDailyChunk(D).orElseThrow();
        assertEquals(2, read.size());
        assertEquals(1600.5, read.get("600519").closePrice(), 1e-9);
        assertTrue(read.get("000001").isSt());

        // 标记覆盖：**行数不变**（由 bars 决定），且价格来自 bars 而不是写入的标记行
        store.upsertDailyChunk(D, List.of(
            new SnapshotRow("600519", D, false, true, false, 1700.0, 1600.0, 1710.0, 1590.0, 3_000_000L, 4e9)));
        assertEquals(2, store.getDailyChunk(D).orElseThrow().size(),
            "标记覆盖不新增行，行数由 bars 决定");
        assertEquals(1600.5, store.getDailyChunk(D).orElseThrow().get("600519").closePrice(), 1e-9,
            "价格必须来自 bars（标记行里的价格字段不参与）");
        assertFalse(store.getDailyChunk(D).orElseThrow().get("600519").liquid(),
            "流动性标记应被覆盖为 false");
        db.close();
    }

    @Test
    void marketContextRoundTrip(@TempDir Path tempDir) throws Exception {
        Files.createDirectories(tempDir.resolve("db2").resolve("store"));
        var db = Database.create(PoolConfig.defaults(
            com.jujin.agent.config.StoragePaths.sqliteUrl(
                tempDir.resolve("db2").resolve("store").resolve("market.db")),
            com.jujin.agent.config.StoragePaths.SQLITE_USER, ""));
        PublicDatabases.migrate(db, StoragePaths.DB_QUOTE);
        var store = new MarketDailyStore(db);
        var ctx = new MarketContextRow(
            D, 65.0, 0.12, 2, 0.03, Map.of("银行", 1.5, "白酒", -0.8));

        store.upsertMarketContext(ctx);
        var all = store.getAllMarketContexts(D.minusDays(1), D.plusDays(1));
        assertEquals(1, all.size());
        assertEquals(65.0, all.get(D).timingScore(), 1e-9);
        assertEquals(1.5, all.get(D).sectorHeat().get("银行"), 1e-9);
        assertEquals(2, all.get(D).trendRegime());
        // drawdown_60d 的列名带数字边界：camelToSnake("drawdown60d")="drawdown60d"
        // ≠ "drawdown_60d" → 读侧匹配不上列，primitive double 静默取 0（曾漏断言）。
        assertEquals(0.12, all.get(D).drawdown60d(), 1e-9,
            "基准60日回撤必须原样读回（列名映射不得丢字段）");
        assertEquals(0.12, store.getMarketContext(D).orElseThrow().drawdown60d(), 1e-9,
            "单日读取同样不得丢字段");
        db.close();
    }
}
