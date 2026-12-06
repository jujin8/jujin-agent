package com.jujin.agent.market.derive;

import com.jujin.agent.market.derive.EventImpactCalculator.EventInput;
import com.jujin.agent.market.derive.EventImpactCalculator.Outcome;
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

class SectorEventRankerTest {

    private static final EventInput EVENT =
        new EventInput(LocalDate.of(2026, 1, 1), "公告", "测试事件", "风险提示");
    private static final StockClassificationPort.Member A = new StockClassificationPort.Member("000001", "甲", "Ind1");
    private static final StockClassificationPort.Member B = new StockClassificationPort.Member("000002", "乙", "Ind1");
    private static final StockClassificationPort.Member C = new StockClassificationPort.Member("000003", "丙", "Ind2");

    @Test
    void equalWeightAggregatesPerSector() {
        var rows = SectorEventRanker.rank(byCode(), classifications(),
            StockClassificationPort.Kind.INDUSTRY, Map.of(), false, false, 1);

        assertEquals(2, rows.size());
        var ind1 = rows.get(0);
        assertEquals("Ind1", ind1.sector());
        assertEquals(2, ind1.samples());
        assertEquals(0.15, ind1.mean20(), 1e-9);
        assertEquals(1.0, ind1.winRate(), 1e-9);
        assertEquals(0.03, ind1.meanExcess20(), 1e-9);
        assertEquals(-0.075, ind1.meanMae20(), 1e-9);

        var ind2 = rows.get(1);
        assertEquals(-0.10, ind2.mean20(), 1e-9);
        assertEquals(0.0, ind2.winRate(), 1e-9);
    }

    @Test
    void marketCapWeightingChangesMeans() {
        var caps = Map.of("000001", 3.0, "000002", 1.0, "000003", 1.0);
        var rows = SectorEventRanker.rank(byCode(), classifications(),
            StockClassificationPort.Kind.INDUSTRY, caps, true, false, 1);

        var ind1 = rows.get(0);
        assertEquals(0.125, ind1.mean20(), 1e-9);
        assertEquals(0.025, ind1.meanExcess20(), 1e-9);
        assertEquals(-0.0625, ind1.meanMae20(), 1e-9);
    }

    @Test
    void zeroWeightsFallBackToEqualWeighting() {
        var caps = Map.of("000001", 0.0, "000002", 0.0, "000003", 0.0);
        var rows = SectorEventRanker.rank(byCode(), classifications(),
            StockClassificationPort.Kind.INDUSTRY, caps, true, false, 1);

        assertEquals(0.15, rows.get(0).mean20(), 1e-9, "全部缺市值时应回退等权");
    }

    @Test
    void neutralizeSubtractsIndustryBaseline() {
        var rows = SectorEventRanker.rank(byCode(), classifications(),
            StockClassificationPort.Kind.CONCEPT, Map.of(), false, true, 1);

        var c1 = rows.get(0);
        assertEquals(2, c1.samples());
        assertEquals(0.0, c1.mean20(), 1e-9, "A=-0.05、B=0.05，均值 0");
        assertEquals(0.5, c1.winRate(), 1e-9, "中性后只有 B 为正");

        var c2 = rows.get(1);
        assertEquals(0.0, c2.mean20(), 1e-9);
        assertEquals(0.0, c2.winRate(), 1e-9);
    }

    @Test
    void industryBaselineUsesWeightedForwardReturns() {
        var means = SectorEventRanker.industryMean20(byCode(), classifications(), Map.of(), false);

        assertEquals(0.15, means.get("Ind1"), 1e-9);
        assertEquals(-0.10, means.get("Ind2"), 1e-9);
    }

    @Test
    void minSamplesFiltersSectors() {
        var rows = SectorEventRanker.rank(byCode(), classifications(),
            StockClassificationPort.Kind.INDUSTRY, Map.of(), false, false, 2);

        assertEquals(1, rows.size());
        assertEquals("Ind1", rows.get(0).sector());
    }

    private static Map<String, List<Outcome>> byCode() {
        var map = new LinkedHashMap<String, List<Outcome>>();
        map.put(A.code(), List.of(outcome(0.10, 0.02, -0.05)));
        map.put(B.code(), List.of(outcome(0.20, 0.04, -0.10)));
        map.put(C.code(), List.of(outcome(-0.10, -0.12, -0.20)));
        return map;
    }

    private static Outcome outcome(double fwd20, double excess20, double mae20) {
        return new Outcome(EVENT, null, fwd20, null, excess20, mae20);
    }

    private static StockClassificationPort classifications() {
        return new FakeClassifications();
    }

    private static final class FakeClassifications implements StockClassificationPort {

        @Override public boolean isEmpty() { return false; }

        @Override public int size() { return 3; }

        @Override public List<Sector> sectors(Kind kind) {
            return switch (kind) {
                case INDUSTRY -> List.of(new Sector("Ind1", 2), new Sector("Ind2", 1));
                case CONCEPT -> List.of(new Sector("C1", 2), new Sector("C2", 1));
            };
        }

        @Override public List<Sector> search(Kind kind, String query, int limit) {
            return sectors(kind);
        }

        @Override public List<Member> match(Kind kind, String query) {
            return switch (kind) {
                case INDUSTRY -> "Ind1".equals(query) ? List.of(A, B)
                    : "Ind2".equals(query) ? List.of(C) : List.of();
                case CONCEPT -> "C1".equals(query) ? List.of(A, B)
                    : "C2".equals(query) ? List.of(C) : List.of();
            };
        }

        @Override public Set<String> codes(Kind kind, String query) {
            var out = new ArrayList<String>();
            for (var member : match(kind, query)) out.add(member.code());
            return Set.copyOf(out);
        }

        @Override public Optional<Member> of(String code) {
            return List.of(A, B, C).stream()
                .filter(member -> member.code().equals(code)).findFirst();
        }
    }
}
