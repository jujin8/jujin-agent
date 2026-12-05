package com.jujin.agent.abilities.portfolio;

import com.jujin.agent.quant.contract.StockScore;
import com.jujin.agent.runtime.tool.AbilityContext;
import com.jujin.agent.runtime.tool.Tool;
import com.jujin.agent.runtime.tool.ToolResult;
import com.jujin.agent.storage.KLineBar;
import com.jujin.agent.storage.Market;
import com.jujin.agent.storage.model.KlinePeriod;
import com.jujin.agent.storage.port.KlineReadPort;
import com.jujin.agent.storage.port.MarketCapPort;
import com.jujin.agent.storage.port.SectorPerfPort;
import com.jujin.agent.storage.port.StockClassificationPort;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class PortfolioAttributionToolTest {

    private static final LocalDate D3 = LocalDate.of(2026, 10, 3);

    @Test
    void formatsIndustryAttributionWithScoresAndTrend() throws Exception {
        var tool = tool(false);
        var r = tool.invoke(Map.of("window", 3, "top", 5));

        assertEquals(com.jujin.agent.runtime.core.ToolStatus.OK, r.status(), r.text());
        assertTrue(r.text().contains("组合归因"), r.text());
        assertTrue(r.text().contains("行业拆解"), r.text());
        assertTrue(r.text().contains("配置效应"), r.text());
        assertTrue(r.text().contains("选股效应"), r.text());
        assertTrue(r.text().contains("银行"), r.text());
        assertTrue(r.text().contains("科技"), r.text());
        assertTrue(r.text().contains("个股贡献"), r.text());
        assertTrue(r.text().contains("行业走势"), r.text());
        assertTrue(r.text().contains("归因合计"), r.text());
        assertTrue(r.text().contains("持仓aigu"), r.text());
    }

    @Test
    void emptyPortfolioSaysSo() throws Exception {
        var tool = tool(true);
        var r = tool.invoke(Map.of());
        assertEquals(com.jujin.agent.runtime.core.ToolStatus.OK, r.status(), r.text());
        assertTrue(r.text().contains("没有持仓"), r.text());
    }

    // ── fakes ──────────────────────────────────────────────

    private static Tool tool(boolean empty) {
        var portfolio = new FakePortfolio(empty);
        var ability = new PortfolioAbility(portfolio, null, null, new FakeKlines(), null,
            classification(), perf(), caps(), scores());
        return ability.toolsFor(AbilityContext.local("CN")).stream()
            .filter(t -> t.name().equals("portfolio_attribution")).findFirst().orElseThrow();
    }

    private static StockClassificationPort classification() {
        var c = new FakeClassification();
        c.add("600001", "甲", "银行");
        c.add("600002", "乙", "银行");
        c.add("600003", "丙", "科技");
        c.add("600005", "戊", "科技");
        c.add("600004", "丁", "消费");
        return c;
    }

    private static SectorPerfPort perf() {
        return new SectorPerfPort() {
            final History h = sampleHistory();
            @Override public Optional<History> history(LocalDate endOrNull, int maxDays) {
                return Optional.of(h);
            }
            @Override public Optional<Result> compute(LocalDate endOrNull, int windowDays) {
                return Optional.empty();
            }
        };
    }

    private static SectorPerfPort.History sampleHistory() {
        var dates = List.of(LocalDate.of(2026, 10, 1), LocalDate.of(2026, 10, 2), D3);
        var index = new LinkedHashMap<String, Integer>();
        for (String code : List.of("600001", "600002", "600003", "600005", "600004")) {
            index.put(code, index.size());
        }
        double[][] returns = new double[3][index.size()];
        returns[0][0] = 0.10;
        returns[0][1] = 0.00;
        returns[0][2] = 0.25;
        returns[0][3] = 0.05;
        returns[0][4] = -0.10;
        return new SectorPerfPort.History(LocalDate.of(2026, 9, 30), dates,
            Map.copyOf(index), returns);
    }

    private static MarketCapPort caps() {
        var caps = Map.of("600001", 100.0, "600002", 300.0, "600003", 200.0,
            "600005", 200.0, "600004", 200.0);
        return dateOrNull -> Optional.of(new MarketCapPort.Caps(D3, caps));
    }

    private static PortfolioAbility.AttributionScores scores() {
        var list = List.of(
            score("600001", "甲", 60, 80), score("600002", "乙", 50, 70),
            score("600003", "丙", 70, 60), score("600005", "戊", 55, 65),
            score("600004", "丁", 40, 90));
        return new PortfolioAbility.AttributionScores() {
            @Override public LocalDate latestDateOnOrBefore(LocalDate date) { return D3; }
            @Override public List<StockScore> query(LocalDate date, int topN, String strategy) {
                return list;
            }
        };
    }

    private static StockScore score(String code, String name, double aigu, double valuation) {
        return new StockScore(code, name, "", 50, 60, 50, 50, 55, 50, 45,
            aigu, valuation, 40, 10, 20, 0, 0, 0, 0, 0);
    }

    // ── fake ports ─────────────────────────────────────────

    private static final class FakePortfolio implements PortfolioPort {
        private final boolean empty;

        FakePortfolio(boolean empty) { this.empty = empty; }

        @Override public PortfolioService.PortfolioState state(String accountId) {
            var holdings = empty ? List.<PortfolioService.Holding>of() : List.of(
                new PortfolioService.Holding("600001", "甲", 100, new BigDecimal("10")),
                new PortfolioService.Holding("600003", "丙", 100, new BigDecimal("16")));
            return new PortfolioService.PortfolioState(new BigDecimal("1000"), List.of(),
                holdings, BigDecimal.ZERO, BigDecimal.ZERO, 0);
        }

        @Override public PortfolioService.Trade execute(String accountId,
                                                       com.jujin.agent.assess.core.DiagnosisResult result,
                                                       BigDecimal currentPrice, Market market) {
            throw new UnsupportedOperationException();
        }

        @Override public PortfolioService.Trade recordTrade(String accountId, String code, String name,
                                                            Side side, int shares, BigDecimal price,
                                                            Market market, String reason) {
            throw new UnsupportedOperationException();
        }
    }

    private static final class FakeKlines implements KlineReadPort {
        @Override public List<KLineBar> query(String code, Market market, KlinePeriod period,
                                              LocalDate from, LocalDate to) {
            double close = switch (code) {
                case "600001" -> 11.0;
                case "600003" -> 20.0;
                default -> 0;
            };
            return List.of(new KLineBar() {
                @Override public LocalDate date() { return D3; }
                @Override public BigDecimal open() { return BigDecimal.valueOf(close); }
                @Override public BigDecimal high() { return BigDecimal.valueOf(close); }
                @Override public BigDecimal low() { return BigDecimal.valueOf(close); }
                @Override public BigDecimal close() { return BigDecimal.valueOf(close); }
                @Override public long volume() { return 1000; }
            });
        }
        @Override public List<KLineBar> queryRaw(String code, Market market, KlinePeriod period,
                                                 LocalDate from, LocalDate to) {
            return query(code, market, period, from, to);
        }
        @Override public List<KLineBar> queryIndex(String code, Market market, KlinePeriod period,
                                                   LocalDate from, LocalDate to) {
            return List.of();
        }
        @Override public Optional<LocalDate> latestDate(String code, Market market, KlinePeriod period) {
            return Optional.of(D3);
        }
        @Override public Optional<LocalDate> earliestDate(String code, Market market, KlinePeriod period) {
            return Optional.of(D3);
        }
        @Override public long count(String code, Market market, KlinePeriod period) { return 1; }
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
            return sectors(kind);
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
