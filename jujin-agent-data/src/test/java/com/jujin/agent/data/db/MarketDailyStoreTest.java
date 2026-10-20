package com.jujin.agent.data.db;

import com.jujin.agent.data.db.MarketDailyStore.SnapshotRow;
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
        assertTrue(MarketDailyStore.decode(D, payload).isEmpty());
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
        assertEquals(0, MarketDailyStore.decodeMatrix(D, payload).size());
    }

    @Test
    void upsertAndReadChunk(@TempDir Path tempDir) throws Exception {
        Files.createDirectories(tempDir.resolve("db1").resolve("store"));
        var db = Database.create(PoolConfig.defaults(
            "jdbc:h2:file:" + tempDir.resolve("db1").resolve("store").resolve("market")
                + ";MODE=MySQL;TRACE_LEVEL_FILE=0",
            "sa", ""));
        var store = new MarketDailyStore(db);

        assertTrue(store.getDailyChunk(D).isEmpty());

        var rows = List.of(
            new SnapshotRow("600519", D, false, true, true, 1600.5, 1590.0, 1610.2, 1585.1, 2_000_000L, 3.2e9),
            new SnapshotRow("000001", D, true, false, false, 0, 0, 0, 0, 0L, 0));
        store.upsertDailyChunk(D, rows);

        var read = store.getDailyChunk(D).orElseThrow();
        assertEquals(2, read.size());
        assertEquals(1600.5, read.get("600519").closePrice(), 1e-9);
        assertTrue(read.get("000001").isSt());

        // 幂等覆盖
        store.upsertDailyChunk(D, List.of(
            new SnapshotRow("600519", D, false, true, true, 1700.0, 1600.0, 1710.0, 1590.0, 3_000_000L, 4e9)));
        assertEquals(1, store.getDailyChunk(D).orElseThrow().size());
        assertEquals(1700.0, store.getDailyChunk(D).orElseThrow().get("600519").closePrice(), 1e-9);
        db.close();
    }

    @Test
    void marketContextRoundTrip(@TempDir Path tempDir) throws Exception {
        Files.createDirectories(tempDir.resolve("db2").resolve("store"));
        var db = Database.create(PoolConfig.defaults(
            "jdbc:h2:file:" + tempDir.resolve("db2").resolve("store").resolve("market")
                + ";MODE=MySQL;TRACE_LEVEL_FILE=0",
            "sa", ""));
        var store = new MarketDailyStore(db);
        var ctx = new PrecomputedFactorStore.MarketContextRow(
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
