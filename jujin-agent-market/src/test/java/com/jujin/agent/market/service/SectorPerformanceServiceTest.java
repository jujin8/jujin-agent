package com.jujin.agent.market.service;

import com.jujin.agent.storage.port.MarketContextRow;
import com.jujin.agent.storage.port.MarketSnapshotPort;
import com.jujin.agent.storage.port.SnapshotMatrix;
import com.jujin.agent.storage.port.SnapshotRow;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

class SectorPerformanceServiceTest {

    private static final LocalDate D1 = LocalDate.of(2026, 11, 20);
    private static final LocalDate D2 = LocalDate.of(2026, 11, 21);
    private static final LocalDate D3 = LocalDate.of(2026, 11, 24);

    @Test
    void computesLatestAndWindowReturns() {
        var service = new SectorPerformanceService(port(Map.of(
            D1, matrix(D1, Map.of("600519", 100.0, "000001", 10.0)),
            D2, matrix(D2, Map.of("600519", 110.0, "000001", 9.0)),
            D3, matrix(D3, Map.of("600519", 121.0, "000001", 9.5, "300750", 50.0)))));

        var result = service.compute(D3, 2).orElseThrow();

        assertEquals(D1, result.window().start());
        assertEquals(D3, result.window().end());
        assertEquals(2, result.days());
        var maotai = result.perf().get("600519");
        assertEquals(0.10, maotai.latestChange(), 1e-9);
        assertEquals(0.21, maotai.windowReturn(), 1e-9);
        var bank = result.perf().get("000001");
        assertEquals(9.5 / 9.0 - 1, bank.latestChange(), 1e-9);
        assertEquals(-0.05, bank.windowReturn(), 1e-9);
        assertFalse(result.perf().containsKey("300750"), "新股没有窗口起点，不参与");
    }

    @Test
    void historyExposesDailyReturnsAndWindowStart() {
        var service = new SectorPerformanceService(port(Map.of(
            D1, matrix(D1, Map.of("600519", 100.0, "000001", 10.0)),
            D2, matrix(D2, Map.of("600519", 110.0, "000001", 9.0)),
            D3, matrix(D3, Map.of("600519", 121.0, "000001", 9.5)))));

        var h = service.history(D3, 2).orElseThrow();

        assertEquals(D1, h.baseDate());
        assertEquals(List.of(D2, D3), h.dates());
        assertEquals(2, h.days());
        assertEquals(110.0 / 100.0 - 1, h.returnAt(0, "600519"), 1e-9);
        assertEquals(121.0 / 110.0 - 1, h.returnAt(1, "600519"), 1e-9);
        assertEquals(121.0 / 100.0 - 1, h.windowReturn(2, "600519"), 1e-9);
        assertEquals(D1, h.startFor(2));
        assertNull(h.returnAt(0, "不存在"));
    }

    @Test
    void shrinksWindowWhenHistoryIsShort() {
        var service = new SectorPerformanceService(port(Map.of(
            D2, matrix(D2, Map.of("600519", 110.0)),
            D3, matrix(D3, Map.of("600519", 121.0)))));

        var result = service.compute(D3, 20).orElseThrow();
        assertEquals(1, result.days());
        assertEquals(D2, result.window().start());
        assertEquals(0.10, result.perf().get("600519").windowReturn(), 1e-9);
    }

    @Test
    void ignoresPartialTailDays() {
        var service = new SectorPerformanceService(port(Map.of(
            D1, matrix(D1, Map.of("600519", 100.0, "000001", 10.0)),
            D2, matrix(D2, Map.of("600519", 110.0, "000001", 10.5)),
            D3, matrix(D3, Map.of("600519", 121.0)))));

        var result = service.compute(null, 2).orElseThrow();
        assertEquals(D2, result.window().end(), "只有 1 只票的尾部半截日应被跳过");
        assertEquals(1, result.days());
    }

    @Test
    void defaultsToLatestAvailableDate() {
        var service = new SectorPerformanceService(port(Map.of(
            D1, matrix(D1, Map.of("600519", 100.0)),
            D2, matrix(D2, Map.of("600519", 110.0)))));

        var result = service.compute(null, 1).orElseThrow();
        assertEquals(D2, result.window().end());
    }

    @Test
    void rejectsInvalidWindowAndEmptyData() {
        var service = new SectorPerformanceService(port(Map.of()));
        assertTrue(service.compute(D3, 20).isEmpty());
        assertThrows(IllegalArgumentException.class, () -> service.compute(D3, 0));
        assertThrows(IllegalArgumentException.class, () -> service.compute(D3, 61));
    }

    // ── helpers ────────────────────────────────────────────

    private static SnapshotMatrix matrix(LocalDate date, Map<String, Double> closes) {
        var sorted = new LinkedHashMap<String, Double>();
        closes.keySet().stream().sorted().forEach(c -> sorted.put(c, closes.get(c)));
        int n = sorted.size();
        var codes = sorted.keySet().toArray(String[]::new);
        var close = new double[n];
        int i = 0;
        for (double c : sorted.values()) close[i++] = c;
        var open = Arrays.copyOf(close, n);
        var high = Arrays.copyOf(close, n);
        var low = Arrays.copyOf(close, n);
        var flags = new byte[n];
        Arrays.fill(flags, (byte) 0b111);
        return new SnapshotMatrix(date, codes, flags, close, open, high, low,
            new long[n], new double[n]);
    }

    private static MarketSnapshotPort port(Map<LocalDate, SnapshotMatrix> matrices) {
        return new MarketSnapshotPort() {
            @Override public Optional<Map<String, SnapshotRow>> getDailyChunk(LocalDate asOf) {
                var m = matrices.get(asOf);
                if (m == null) return Optional.empty();
                var out = new LinkedHashMap<String, SnapshotRow>();
                for (int i = 0; i < m.size(); i++) out.put(m.codes()[i], m.get(m.codes()[i]));
                return Optional.of(out);
            }
            @Override public Optional<SnapshotMatrix> getDailyChunkMatrix(LocalDate asOf) {
                return Optional.ofNullable(matrices.get(asOf));
            }
            @Override public Map<LocalDate, SnapshotMatrix> getAllChunkMatrices(LocalDate from,
                                                                              LocalDate to) {
                return matrices;
            }
            @Override public Optional<MarketContextRow> getMarketContext(LocalDate asOf) {
                return Optional.empty();
            }
            @Override public Map<LocalDate, MarketContextRow> getAllMarketContexts(LocalDate from,
                                                                                  LocalDate to) {
                return Map.of();
            }
            @Override public void upsertDailyChunk(LocalDate asOf, List<SnapshotRow> rows) {
                throw new UnsupportedOperationException();
            }
            @Override public void upsertMarketContext(MarketContextRow ctx) {
                throw new UnsupportedOperationException();
            }
            @Override public void upsertMarketContextBatch(List<MarketContextRow> rows) {
                throw new UnsupportedOperationException();
            }
        };
    }
}
