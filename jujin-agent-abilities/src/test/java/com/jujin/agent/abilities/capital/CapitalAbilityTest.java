package com.jujin.agent.abilities.capital;

import com.jujin.agent.runtime.core.Sensitivity;
import com.jujin.agent.runtime.core.ToolStatus;
import com.jujin.agent.runtime.tool.AbilityContext;
import com.jujin.agent.runtime.tool.Tool;
import com.jujin.agent.storage.DatedLine;
import com.jujin.agent.storage.port.ConsensusRecord;
import com.jujin.agent.storage.port.MarginRecord;
import com.jujin.agent.storage.port.Snapshot;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class CapitalAbilityTest {

    private static final LocalDate D1 = LocalDate.of(2026, 11, 22);
    private static final LocalDate D2 = LocalDate.of(2026, 11, 23);
    private static final LocalDate D3 = LocalDate.of(2026, 11, 24);

    @Test
    void declaresThreeReadTools() {
        var tools = new CapitalAbility(new FakeSource(), null)
            .toolsFor(AbilityContext.local("CN"));
        assertEquals(List.of("get_fund_flow", "get_margin", "get_consensus"),
            tools.stream().map(Tool::name).toList());
        for (var t : tools) {
            assertEquals(Sensitivity.READ, t.sensitivity(), t.name());
            assertNotNull(t.whenToUse(), t.name());
            assertEquals("object", t.parametersSchema().get("type"), t.name());
        }
    }

    @Test
    void marginShowsBalanceNetBuyAndWindowChange() throws Exception {
        var tool = tool("get_margin");
        var r = tool.invoke(Map.of("code", "600519", "days", 3));

        assertEquals(ToolStatus.OK, r.status(), r.text());
        assertTrue(r.text().contains("融资余额 145.11"), r.text());
        assertTrue(r.text().contains("净买入 -1.46"), r.text());
        assertTrue(r.text().contains("近 3 日余额变化 +5.11"), r.text());
        assertTrue(r.text().contains("2026-11-22 余额 140.00"), r.text());
    }

    @Test
    void consensusShowsFiscalYearAndRevision() throws Exception {
        var tool = tool("get_consensus");
        var r = tool.invoke(Map.of("code", "600519"));

        assertEquals(ToolStatus.OK, r.status(), r.text());
        assertTrue(r.text().contains("FY2028"), r.text());
        assertTrue(r.text().contains("33 家"), r.text());
        assertTrue(r.text().contains("EPS 74.85"), r.text());
        assertTrue(r.text().contains("同一财年修正"), r.text());
        assertTrue(r.text().contains("74.00 → 74.85"), r.text());
    }

    @Test
    void fundFlowShowsLatestTextAndHistory() throws Exception {
        var tool = tool("get_fund_flow");
        var r = tool.invoke(Map.of("code", "600519", "days", 2));

        assertEquals(ToolStatus.OK, r.status(), r.text());
        assertTrue(r.text().contains("主力方向: 主力流入"), r.text());
        assertTrue(r.text().contains("最近记录"), r.text());
        assertTrue(r.text().contains("覆盖有限"), r.text());
    }

    @Test
    void emptyDataFailsExplicitly() throws Exception {
        var empty = new CapitalAbility(new FakeSource() {
            @Override public List<DatedLine> fundFlow(String code) { return List.of(); }
            @Override public List<MarginRecord> margin(String code, LocalDate asOf) { return List.of(); }
            @Override public List<Snapshot> consensus(String code, LocalDate asOf) { return List.of(); }
        }, null);
        for (String name : List.of("get_fund_flow", "get_margin", "get_consensus")) {
            var tool = empty.toolsFor(AbilityContext.local("CN")).stream()
                .filter(t -> t.name().equals(name)).findFirst().orElseThrow();
            var r = tool.invoke(Map.of("code", "600519"));
            assertEquals(ToolStatus.FAILED, r.status(), name);
            assertTrue(r.text().contains("本地没有"), name + "：" + r.text());
        }
    }

    @Test
    void rejectsNonCnAndBadCode() throws Exception {
        var us = new CapitalAbility(new FakeSource(), null)
            .toolsFor(AbilityContext.local("US")).stream()
            .filter(t -> t.name().equals("get_margin")).findFirst().orElseThrow();
        assertEquals(ToolStatus.FAILED, us.invoke(Map.of("code", "600519")).status());

        var tool = tool("get_margin");
        assertEquals(ToolStatus.FAILED, tool.invoke(Map.of("code", "AAPL")).status());
    }

    private static Tool tool(String name) {
        return new CapitalAbility(new FakeSource(), null)
            .toolsFor(AbilityContext.local("CN")).stream()
            .filter(t -> t.name().equals(name)).findFirst().orElseThrow();
    }

    private static class FakeSource implements CapitalAbility.CapitalSource {
        @Override public List<DatedLine> fundFlow(String code) {
            return List.of(
                new DatedLine(D2, "个股资金流向（来源：东方财富）:\n  主力方向: 主力流入\n"),
                new DatedLine(D3, "个股资金流向（来源：东方财富）:\n  主力方向: 主力流入\n"));
        }

        @Override public List<MarginRecord> margin(String code, LocalDate asOf) {
            return List.of(
                row(D1, 140.0, -1.0, 0.8),
                row(D2, 146.57, 3.81, 0.81),
                row(D3, 145.11, -1.46, 0.80));
        }

        @Override public List<Snapshot> consensus(String code, LocalDate asOf) {
            return List.of(
                new Snapshot(LocalDate.of(2026, 11, 7), List.of(
                    new ConsensusRecord("2028", 30, 74.0, 20.0, null))),
                new Snapshot(LocalDate.of(2026, 11, 25), List.of(
                    new ConsensusRecord("2028", 33, 74.85, 19.5, null))));
        }

        private static MarginRecord row(LocalDate d, double bal, double net, double ratio) {
            return new MarginRecord(d, bd(bal), bd(1.0), bd(net), bd(0.2), bd(-1.1), bd(-4.4),
                bd(ratio), bd(3.3));
        }

        private static BigDecimal bd(double v) { return BigDecimal.valueOf(v); }
    }
}
