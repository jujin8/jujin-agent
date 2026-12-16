package com.jujin.agent.quant.portfolio;

import com.jujin.agent.quant.contract.StockScore;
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

class PortfolioAttributionCalculatorTest {

    @Test
    void decomposesPortfolioByIndustryWithBrinsonAndScores() {
        var history = history(Map.of(
            "600001", 0.10, "600002", 0.00,
            "600003", 0.25, "600005", 0.05,
            "600004", -0.10), 3);
        var cls = new FakeClassification();
        cls.add("600001", "甲", "银行");
        cls.add("600002", "乙", "银行");
        cls.add("600003", "丙", "科技");
        cls.add("600005", "戊", "科技");
        cls.add("600004", "丁", "消费");
        var caps = Map.of("600001", 100.0, "600002", 300.0,
            "600003", 200.0, "600005", 200.0, "600004", 200.0);
        var scores = Map.of(
            "600001", score("600001", "甲", 60, 80),
            "600002", score("600002", "乙", 50, 70),
            "600003", score("600003", "丙", 70, 60),
            "600005", score("600005", "戊", 55, 65),
            "600004", score("600004", "丁", 40, 90));
        var holdings = List.of(
            new PortfolioAttributionCalculator.HoldingInput("600001", "甲", 100, 11.0, "银行"),
            new PortfolioAttributionCalculator.HoldingInput("600003", "丙", 100, 20.0, "科技"));

        var r = PortfolioAttributionCalculator.compute(holdings, 1000, history, cls,
            caps, true, scores, new int[]{3});

        // 期初：现金 1000 + 甲 1000 + 丙 1600 = 3600；期末 1000+1100+2000 = 4100
        assertEquals(3600, r.startTotal(), 1e-9);
        assertEquals(4100, r.endTotal(), 1e-9);
        assertEquals(4100.0 / 3600.0 - 1, r.portfolioReturn(), 1e-9);
        assertEquals(0.05, r.benchmarkReturn(), 1e-9);
        assertEquals(1000.0 / 3600.0, r.cashWeight(), 1e-9);

        var bank = row(r, "银行");
        assertEquals(1000.0 / 3600.0, bank.pWeight(), 1e-9);
        assertEquals(0.4, bank.bWeight(), 1e-9);
        assertEquals(0.10, bank.pReturn(), 1e-9);
        assertEquals(0.025, bank.bReturn(), 1e-9);
        assertEquals((1000.0 / 3600.0 - 0.4) * 0.025, bank.allocation(), 1e-9);
        assertEquals(1000.0 / 3600.0 * (0.10 - 0.025), bank.selection(), 1e-9);
        assertEquals(0.017777777777777778, bank.contribution(), 1e-9);
        assertEquals(60.0, bank.pAigu(), 1e-9);
        // 基准 aigu = (100*60 + 300*50)/400
        assertEquals(52.5, bank.bAigu(), 1e-9);

        var tech = row(r, "科技");
        assertEquals(1600.0 / 3600.0, tech.pWeight(), 1e-9);
        assertEquals(0.15, tech.bReturn(), 1e-9);
        assertEquals(0.05111111111111111, tech.contribution(), 1e-9);

        var consumer = row(r, "消费");
        assertEquals(0.0, consumer.pWeight(), 1e-9);
        assertEquals(0.02, consumer.allocation(), 1e-9);
        assertEquals(0.0, consumer.selection(), 1e-9);

        double sum = r.industries().stream()
            .mapToDouble(PortfolioAttributionCalculator.IndustryRow::contribution).sum();
        assertEquals(r.portfolioReturn() - r.benchmarkReturn(), sum, 1e-9);

        assertEquals(2, r.holdings().size());
        var top = r.holdings().get(0);
        assertEquals("600003", top.code());
        assertEquals(1600.0 / 3600.0, top.weight(), 1e-9);
        assertEquals(1600.0 / 3600.0 * 0.25, top.contribution(), 1e-9);

        assertEquals(2, r.trends().size());
        var bankTrend = r.trends().stream()
            .filter(t -> t.industry().equals("银行")).findFirst().orElseThrow();
        assertEquals(0.025, bankTrend.returns().get(3), 1e-9);
        assertEquals(2, bankTrend.rank());
        assertEquals(3, bankTrend.peers());
    }

    @Test
    void equalWeightingAndMissingPricesAreCounted() {
        var history = history(Map.of("600001", 0.10, "600002", 0.00), 3);
        var cls = new FakeClassification();
        cls.add("600001", "甲", "银行");
        cls.add("600002", "乙", "银行");
        var holdings = List.of(
            new PortfolioAttributionCalculator.HoldingInput("600001", "甲", 100, 11.0, "银行"),
            new PortfolioAttributionCalculator.HoldingInput("600009", "无行情", 100, 0.0, "银行"));

        var r = PortfolioAttributionCalculator.compute(holdings, 0, history, cls,
            Map.of(), false, Map.of(), new int[]{3});

        assertEquals(1, r.skipped());
        assertEquals(1, r.industries().stream().filter(i -> i.holdings() > 0).count());
        assertEquals(0.05, r.industries().get(0).bReturn(), 1e-9, "等权基准：(10%+0)/2");
    }

    @Test
    void marketCapModeFallsBackToEqualWeightWhenCapsMissing() {
        var history = history(Map.of("600001", 0.10, "600002", 0.00), 3);
        var cls = new FakeClassification();
        cls.add("600001", "甲", "银行");
        cls.add("600002", "乙", "银行");
        var holdings = List.of(
            new PortfolioAttributionCalculator.HoldingInput("600001", "甲", 100, 11.0, "银行"));

        var r = PortfolioAttributionCalculator.compute(holdings, 0, history, cls,
            Map.of(), true, Map.of(), new int[]{3});

        var bank = row(r, "银行");
        assertEquals(0.05, bank.bReturn(), 1e-9, "缺市值时主收益退回等权");
        var trend = r.trends().stream().filter(t -> t.industry().equals("银行"))
            .findFirst().orElseThrow();
        assertEquals(0.05, trend.returns().get(3), 1e-9,
            "缺市值时窗口趋势也要退回等权，不能给 NaN");
    }

    // ── helpers ────────────────────────────────────────────

    private static PortfolioAttributionCalculator.IndustryRow row(
        PortfolioAttributionCalculator.Result r, String industry) {
        return r.industries().stream().filter(i -> i.industry().equals(industry))
            .findFirst().orElseThrow();
    }

    private static StockScore score(String code, String name, double aigu, double valuation) {
        return new StockScore(code, name, "", 50, 60, 50, 50, 55, 50, 45,
            aigu, valuation, 40, 10, 20, 0, 0, 0, 0, 0);
    }

    private static SectorPerfPort.History history(Map<String, Double> windowReturns, int days) {
        var dates = new ArrayList<LocalDate>();
        for (int i = 1; i <= days; i++) dates.add(LocalDate.of(2026, 10, i));
        var index = new LinkedHashMap<String, Integer>();
        for (String code : windowReturns.keySet()) index.put(code, index.size());
        double[][] returns = new double[days][index.size()];
        for (var e : index.entrySet()) returns[0][e.getValue()] = windowReturns.get(e.getKey());
        return new SectorPerfPort.History(LocalDate.of(2026, 9, 30),
            List.copyOf(dates), Map.copyOf(index), returns);
    }

    private static final class FakeClassification implements StockClassificationPort {
        private final Map<String, Member> byCode = new LinkedHashMap<>();
        private final Map<String, List<Member>> industries = new LinkedHashMap<>();

        void add(String code, String name, String industry) {
            var m = new Member(code, name, industry);
            byCode.put(code, m);
            industries.computeIfAbsent(industry, k -> new ArrayList<>()).add(m);
        }

        @Override public boolean isEmpty() { return byCode.isEmpty(); }
        @Override public int size() { return byCode.size(); }

        @Override public List<Sector> sectors(Kind kind) {
            if (kind == Kind.CONCEPT) return List.of();
            var out = new ArrayList<Sector>();
            industries.forEach((k, v) -> out.add(new Sector(k, v.size())));
            return out;
        }

        @Override public List<Sector> search(Kind kind, String query, int limit) {
            var out = new ArrayList<Sector>();
            for (var s : sectors(kind)) {
                if (query == null || s.name().contains(query)) {
                    out.add(s);
                    if (limit > 0 && out.size() >= limit) break;
                }
            }
            return out;
        }

        @Override public List<Member> match(Kind kind, String query) {
            return kind == Kind.INDUSTRY ? industries.getOrDefault(query, List.of()) : List.of();
        }

        @Override public Set<String> codes(Kind kind, String query) {
            var out = new java.util.LinkedHashSet<String>();
            for (var m : match(kind, query)) out.add(m.code());
            return out;
        }

        @Override public Optional<Member> of(String code) {
            return Optional.ofNullable(byCode.get(code));
        }
    }
}
