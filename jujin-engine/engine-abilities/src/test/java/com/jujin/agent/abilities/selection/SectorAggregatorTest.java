package com.jujin.agent.abilities.selection;

import com.jujin.agent.quant.selection.SectorAggregator;

import com.jujin.agent.quant.contract.StockScore;
import com.jujin.agent.storage.port.SectorPerfPort;
import com.jujin.agent.storage.port.StockClassificationPort;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class SectorAggregatorTest {

    @Test
    void aggregatesStrengthDistributionScoresAndTopMembers() {
        var members = List.of(
            member("000001", "平安银行", "银行Ⅱ"),
            member("600000", "ST浦发", "银行Ⅱ"),
            member("601398", "工商银行", "银行Ⅱ"));
        var perf = Map.of(
            "000001", new SectorPerfPort.Perf(-0.01, 0.05),
            "600000", new SectorPerfPort.Perf(0.03, 0.08),
            "601398", new SectorPerfPort.Perf(null, 0.02));
        var scores = Map.of(
            "000001", score("000001", "平安银行", 60, 50),
            "600000", score("600000", "ST浦发", 65, 55),
            "601398", score("601398", "工商银行", 50, 70));

        var agg = SectorAggregator.aggregate("银行Ⅱ", members, perf, scores, true, 2);

        assertEquals(3, agg.members());
        assertEquals(2, agg.eligible(), "ST 应被排除");
        assertEquals(2, agg.priced());
        assertEquals(2, agg.scored());

        assertEquals(0.035, agg.meanWindow(), 1e-9);
        assertEquals(0.035, agg.medianWindow(), 1e-9);
        assertEquals(-0.01, agg.meanLatest(), 1e-9, "只有 000001 有最新日涨跌");
        assertEquals(0, agg.up());
        assertEquals(1, agg.down());
        assertEquals(0, agg.flat());
        assertEquals(1, agg.buckets()[3], "-1% 落在 -2~0 桶");

        assertEquals(60, agg.medianValuation(), 1e-9);
        assertEquals(55, agg.medianAigu(), 1e-9);
        assertEquals("000001", agg.bestCode());
        assertEquals("000001", agg.worstCode());
        assertEquals(List.of("000001", "601398"),
            agg.top().stream().map(StockScore::code).toList());

        var withSt = SectorAggregator.aggregate("银行Ⅱ", members, perf, scores, false, 0);
        assertEquals(3, withSt.eligible());
        assertEquals(3, withSt.scored());
    }

    @Test
    void mcapWeightingUsesCapsAndFallsBackWhenMissing() {
        var members = List.of(
            member("000001", "平安银行", "银行Ⅱ"),
            member("601398", "工商银行", "银行Ⅱ"));
        var perf = Map.of(
            "000001", new SectorPerfPort.Perf(null, 0.05),
            "601398", new SectorPerfPort.Perf(null, 0.02));
        var caps = Map.of("000001", 100.0, "601398", 900.0);

        var weighted = SectorAggregator.aggregate("银行Ⅱ", members, perf, Map.of(),
            false, 0, SectorAggregator.Weighting.MCAP, caps);
        assertEquals(0.023, weighted.meanWindow(), 1e-9);
        assertEquals(2, weighted.capCovered());

        var fallback = SectorAggregator.aggregate("银行Ⅱ", members, perf, Map.of(),
            false, 0, SectorAggregator.Weighting.MCAP, Map.of());
        assertEquals(0.035, fallback.meanWindow(), 1e-9, "没有市值时回退等权");
        assertEquals(0, fallback.capCovered());
    }

    @Test
    void multiWindowAggregatesAllWindowsInOnePass() {
        var history = history(
            Map.of("000001", new double[]{0.01, 0.02, 0.03},
                "601398", new double[]{0.00, -0.01, 0.04}));
        var members = List.of(
            member("000001", "平安银行", "银行Ⅱ"),
            member("601398", "工商银行", "银行Ⅱ"));

        var multi = SectorAggregator.aggregateMulti("银行Ⅱ", members, history,
            new int[]{1, 3}, Map.of(), false, 0,
            SectorAggregator.Weighting.EQUAL, Map.of());

        assertEquals(0.035, multi.windowMeans().get(1), 1e-9);
        double a = 1.01 * 1.02 * 1.03 - 1;
        double b = 0.99 * 1.04 - 1;
        assertEquals((a + b) / 2, multi.windowMeans().get(3), 1e-9);
        assertEquals(multi.windowMeans().get(3), multi.base().meanWindow(), 1e-9);
    }

    private static SectorPerfPort.History history(Map<String, double[]> returns) {
        int days = returns.values().iterator().next().length;
        var dates = new java.util.ArrayList<java.time.LocalDate>();
        for (int i = 1; i <= days; i++) {
            dates.add(java.time.LocalDate.of(2026, 10, i));
        }
        var index = new java.util.LinkedHashMap<String, Integer>();
        for (String code : returns.keySet()) index.put(code, index.size());
        double[][] matrix = new double[days][index.size()];
        for (var e : index.entrySet()) {
            matrix[0][e.getValue()] = Double.NaN;
        }
        for (var e : index.entrySet()) {
            double[] vals = returns.get(e.getKey());
            matrix[0][e.getValue()] = vals[0];
            for (int d = 1; d < days; d++) {
                matrix[d][e.getValue()] = vals[d];
            }
        }
        return new SectorPerfPort.History(java.time.LocalDate.of(2026, 9, 30),
            List.copyOf(dates), Map.copyOf(index), matrix);
    }

    @Test
    void emptySamplesAreNanNotZero() {
        var agg = SectorAggregator.aggregate("空板块", List.of(), Map.of(), Map.of(), false, 0);
        assertTrue(Double.isNaN(agg.meanWindow()));
        assertTrue(Double.isNaN(agg.medianValuation()));
        assertTrue(Double.isNaN(agg.upRatio()));
        assertNull(agg.bestCode());
        assertTrue(agg.top().isEmpty());
    }

    @Test
    void bucketsCoverTheWholeRange() {
        assertEquals(0, SectorAggregator.bucket(-0.10));
        assertEquals(1, SectorAggregator.bucket(-0.07));
        assertEquals(2, SectorAggregator.bucket(-0.03));
        assertEquals(3, SectorAggregator.bucket(-0.01));
        assertEquals(4, SectorAggregator.bucket(0.01));
        assertEquals(5, SectorAggregator.bucket(0.03));
        assertEquals(6, SectorAggregator.bucket(0.07));
        assertEquals(7, SectorAggregator.bucket(0.10));
    }

    private static StockClassificationPort.Member member(String code, String name, String industry) {
        return new StockClassificationPort.Member(code, name, industry);
    }

    private static StockScore score(String code, String name, double aigu, double valuation) {
        return new StockScore(code, name, "", 50, 60, 50, 50, 55, 50, 45,
            aigu, valuation, 40, 10, 20, 0, 0, 0, 0, 0);
    }
}
