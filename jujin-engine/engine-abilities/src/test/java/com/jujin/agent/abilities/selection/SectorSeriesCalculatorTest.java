package com.jujin.agent.abilities.selection;

import com.jujin.agent.quant.selection.SectorSeriesCalculator;

import com.jujin.agent.quant.selection.SectorAggregator;

import com.jujin.agent.storage.port.SectorPerfPort;
import com.jujin.agent.storage.port.StockClassificationPort;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class SectorSeriesCalculatorTest {

    @Test
    void equalWeightSeriesAndIndustryNeutralization() {
        var h = history(Map.of(
            "600001", new double[]{0.10, 0.00, 0.00},
            "600002", new double[]{0.00, 0.10, 0.00},
            "600003", new double[]{-0.10, 0.00, 0.00}));
        var cls = new FakeClassification();
        cls.add("600001", "甲", "行业X");
        cls.add("600002", "乙", "行业X");
        cls.add("600003", "丙", "行业Y");
        var caps = Map.of("600001", 100.0, "600002", 300.0, "600003", 600.0);
        var members = List.of(cls.entry("600001"));

        var ctx = SectorSeriesCalculator.context(h, cls, caps,
            SectorAggregator.Weighting.EQUAL, false);
        var plain = SectorSeriesCalculator.series("概念", members, ctx,
            SectorAggregator.Weighting.EQUAL, false, new int[]{1, 3}, false);
        var neutral = SectorSeriesCalculator.series("概念", members, ctx,
            SectorAggregator.Weighting.EQUAL, true, new int[]{1, 3}, false);

        assertEquals(0.10, plain.cumulative(), 1e-9);
        // day0 甲 +10% 减行业 +5% = +5%；day1 甲 0 减行业 +5% = -5%；累计 -0.25%
        assertEquals(-0.0025, neutral.cumulative(), 1e-9);
        assertEquals(-0.0025, neutral.windowReturns().get(3), 1e-9);
        assertEquals(0.0, neutral.windowReturns().get(1), 1e-9);
        assertEquals(1.0, neutral.points().get(0).upRatio(), 1e-9);
        assertTrue(neutral.neutralized());
    }

    @Test
    void mcapWeightingChangesReturnAndCoverage() {
        var h = history(Map.of(
            "600001", new double[]{0.10, 0.00, 0.00},
            "600002", new double[]{0.00, 0.10, 0.00},
            "600003", new double[]{-0.10, 0.00, 0.00}));
        var cls = new FakeClassification();
        cls.add("600001", "甲", "行业X");
        cls.add("600002", "乙", "行业X");
        cls.add("600003", "丙", "行业Y");
        var caps = Map.of("600001", 100.0, "600002", 300.0, "600003", 600.0);
        var members = List.of(cls.entry("600001"), cls.entry("600002"));

        var ctx = SectorSeriesCalculator.context(h, cls, caps,
            SectorAggregator.Weighting.MCAP, false);
        var series = SectorSeriesCalculator.series("行业X", members, ctx,
            SectorAggregator.Weighting.MCAP, false, new int[]{1, 3}, false);

        // day0: (0.10*100 + 0*300)/400 = +2.5%
        assertEquals(0.025, series.points().get(0).change(), 1e-9);
        assertEquals(2, series.capCovered());
        assertEquals(1.025 * 1.075 - 1, series.windowReturns().get(3), 1e-9);
    }

    // ── helpers ────────────────────────────────────────────

    private static SectorPerfPort.History history(Map<String, double[]> returns) {
        int days = returns.values().iterator().next().length;
        var dates = new ArrayList<LocalDate>();
        for (int i = 1; i <= days; i++) dates.add(LocalDate.of(2026, 10, i));
        var index = new LinkedHashMap<String, Integer>();
        for (String code : returns.keySet()) index.put(code, index.size());
        double[][] matrix = new double[days][index.size()];
        for (var e : index.entrySet()) {
            double[] vals = returns.get(e.getKey());
            for (int d = 0; d < days; d++) matrix[d][e.getValue()] = vals[d];
        }
        return new SectorPerfPort.History(LocalDate.of(2026, 9, 30),
            List.copyOf(dates), Map.copyOf(index), matrix);
    }

    private static final class FakeClassification implements StockClassificationPort {
        private final Map<String, Member> byCode = new LinkedHashMap<>();

        void add(String code, String name, String industry) {
            byCode.put(code, new Member(code, name, industry));
        }

        Member entry(String code) { return byCode.get(code); }

        @Override public boolean isEmpty() { return byCode.isEmpty(); }
        @Override public int size() { return byCode.size(); }
        @Override public List<Sector> sectors(Kind kind) { return List.of(); }
        @Override public List<Sector> search(Kind kind, String query, int limit) { return List.of(); }
        @Override public List<Member> match(Kind kind, String query) { return List.of(); }
        @Override public Set<String> codes(Kind kind, String query) { return Set.of(); }
        @Override public Optional<Member> of(String code) { return Optional.ofNullable(byCode.get(code)); }
    }
}
