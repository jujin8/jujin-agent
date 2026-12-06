package com.jujin.agent.quant.selection;

import com.jujin.agent.storage.port.SectorPerfPort;
import com.jujin.agent.storage.port.StockClassificationPort;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/** 板块基线/排行测试共用的小样本：A/B 属于 Ind1，C 属于 Ind2。 */
final class SectorTestFixtures {

    static final LocalDate BASE = LocalDate.of(2026, 1, 1);
    static final StockClassificationPort.Member A = new StockClassificationPort.Member("A", "甲", "Ind1");
    static final StockClassificationPort.Member B = new StockClassificationPort.Member("B", "乙", "Ind1");
    static final StockClassificationPort.Member C = new StockClassificationPort.Member("C", "丙", "Ind2");

    private SectorTestFixtures() {}

    /** 两天收益：A 每日 +10%，B +20%，C +5%。 */
    static SectorPerfPort.History history() {
        var index = new LinkedHashMap<String, Integer>();
        index.put(A.code(), 0);
        index.put(B.code(), 1);
        index.put(C.code(), 2);
        return new SectorPerfPort.History(BASE,
            List.of(BASE.plusDays(1), BASE.plusDays(2)), index,
            new double[][]{
                {0.10, 0.20, 0.05},
                {0.10, 0.20, 0.05}});
    }

    static StockClassificationPort classifications() {
        return new FakeClassifications();
    }

    private static final class FakeClassifications implements StockClassificationPort {

        @Override public boolean isEmpty() { return false; }

        @Override public int size() { return 3; }

        @Override public List<Sector> sectors(Kind kind) {
            return kind == Kind.INDUSTRY
                ? List.of(new Sector("Ind1", 2), new Sector("Ind2", 1))
                : List.of();
        }

        @Override public List<Sector> search(Kind kind, String query, int limit) {
            return sectors(kind);
        }

        @Override public List<Member> match(Kind kind, String query) {
            if (kind != Kind.INDUSTRY) return List.of();
            return "Ind1".equals(query) ? List.of(A, B)
                : "Ind2".equals(query) ? List.of(C) : List.of();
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
