package com.jujin.agent.abilities.valuation;

import com.jujin.agent.abilities.valuation.SectorValuationView;

import com.jujin.agent.runtime.core.Sensitivity;
import com.jujin.agent.runtime.core.ToolStatus;
import com.jujin.agent.runtime.tool.AbilityContext;
import com.jujin.agent.runtime.tool.Tool;
import com.jujin.agent.storage.port.StockClassificationPort;
import com.jujin.agent.storage.port.ValuationRecord;
import com.jujin.agent.storage.port.ValuationSnapshotPort;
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

class ValuationAbilityTest {

    private static final LocalDate D1 = LocalDate.of(2026, 11, 20);
    private static final LocalDate D2 = LocalDate.of(2026, 11, 21);
    private static final LocalDate D3 = LocalDate.of(2026, 11, 24);

    @Test
    void declaresSingleReadTool() {
        var tools = ability().toolsFor(AbilityContext.local("CN"));
        assertEquals(List.of("get_valuation"),
            tools.stream().map(Tool::name).toList());
        for (var t : tools) {
            assertEquals(Sensitivity.READ, t.sensitivity(), t.name());
            assertNotNull(t.whenToUse(), t.name());
        }
    }

    @Test
    void singleStockShowsPercentileAndIndustryComparison() throws Exception {
        var tool = tool("get_valuation");
        var r = tool.invoke(Map.of("code", "600519"));

        assertEquals(ToolStatus.OK, r.status(), r.text());
        assertTrue(r.text().contains("PE(TTM) 20.00"), r.text());
        assertTrue(r.text().contains("PE 33%"), r.text());
        assertTrue(r.text().contains("行业（白酒）"), r.text());
        assertTrue(r.text().contains("PE 中位 25.00"), r.text());
        assertTrue(r.text().contains("PE 折价 20.0%"), r.text());
        assertTrue(r.text().contains("总市值"), r.text());
        assertTrue(r.text().contains("\"percentile\":{\"pe\":\"33%\""), r.text());
    }

    @Test
    void sectorValuationViewShowsMedianRangeAndExtremes() {
        var latest = new ValuationSnapshotPort.Snapshot(D3, Map.of(
            "600519", rec(D3, 20, 7, 9, 2.5e12),
            "000858", rec(D3, 30, 10, 12, 5e11)));
        var r = SectorValuationView.render(date -> Optional.of(latest),
            classification(), "industry", "白酒", null, 5);

        assertEquals(ToolStatus.OK, r.status(), r.text());
        assertTrue(r.text().contains("行业估值：白酒"), r.text());
        assertTrue(r.text().contains("PE 中位 25.00（20.00~30.00）"), r.text());
        assertTrue(r.text().contains("PE 最低"), r.text());
        assertTrue(r.text().contains("600519"), r.text());
        assertTrue(r.text().contains("000858"), r.text());
        assertTrue(r.text().contains("总市值"), r.text());
    }

    @Test
    void emptyDataFailsExplicitly() throws Exception {
        var empty = new ValuationAbility(new FakeSource(Map.of(), Map.of()), classification(), null);
        var get = empty.toolsFor(AbilityContext.local("CN")).stream()
            .filter(t -> t.name().equals("get_valuation")).findFirst().orElseThrow();
        var r = get.invoke(Map.of("code", "600519"));
        assertEquals(ToolStatus.FAILED, r.status(), r.text());
        assertTrue(r.text().contains("没有 600519 的估值数据"), r.text());

        var ind = SectorValuationView.render(date -> Optional.empty(),
            classification(), "industry", "白酒", null, 5);
        assertEquals(ToolStatus.FAILED, ind.status(), ind.text());
    }

    @Test
    void rejectsNonCnAndBadCode() throws Exception {
        var us = ability().toolsFor(AbilityContext.local("US")).stream()
            .filter(t -> t.name().equals("get_valuation")).findFirst().orElseThrow();
        assertEquals(ToolStatus.FAILED, us.invoke(Map.of("code", "600519")).status());

        assertEquals(ToolStatus.FAILED, tool("get_valuation").invoke(Map.of("code", "AAPL")).status());
    }

    // ── fakes ──────────────────────────────────────────────

    private static ValuationAbility ability() {
        var latest = new ValuationSnapshotPort.Snapshot(D3, Map.of(
            "600519", rec(D3, 20, 7, 9, 2.5e12),
            "000858", rec(D3, 30, 10, 12, 5e11)));
        var history = Map.of(
            "600519", List.of(rec(D1, 25, 8, 10, 2.4e12),
                rec(D2, 24, 7.5, 9.5, 2.45e12),
                rec(D3, 20, 7, 9, 2.5e12)));
        return new ValuationAbility(new FakeSource(Map.of(D3, latest), history),
            classification(), null);
    }

    private static Tool tool(String name) {
        return ability().toolsFor(AbilityContext.local("CN")).stream()
            .filter(t -> t.name().equals(name)).findFirst().orElseThrow();
    }

    private static StockClassificationPort classification() {
        var c = new FakeClassification();
        c.add("600519", "贵州茅台", "白酒");
        c.add("000858", "五粮液", "白酒");
        c.add("600000", "浦发银行", "银行Ⅱ");
        return c;
    }

    private static ValuationRecord rec(LocalDate d, double pe, double pb, double ps, double mcap) {
        return new ValuationRecord(d, bd(pe), bd(pb), bd(ps), bd(20), bd(mcap));
    }

    private static BigDecimal bd(double v) { return BigDecimal.valueOf(v); }

    private static final class FakeSource implements ValuationAbility.ValuationSource {
        final Map<LocalDate, ValuationSnapshotPort.Snapshot> snaps;
        final Map<String, List<ValuationRecord>> histories;

        FakeSource(Map<LocalDate, ValuationSnapshotPort.Snapshot> snaps,
                    Map<String, List<ValuationRecord>> histories) {
            this.snaps = snaps;
            this.histories = histories;
        }

        @Override public Optional<ValuationSnapshotPort.Snapshot> snapshot(LocalDate date) {
            if (snaps.isEmpty()) return Optional.empty();
            if (date == null) return Optional.of(snaps.values().iterator().next());
            return Optional.ofNullable(snaps.get(date));
        }

        @Override public List<ValuationRecord> history(String code, LocalDate asOf) {
            return histories.getOrDefault(code, List.of());
        }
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
