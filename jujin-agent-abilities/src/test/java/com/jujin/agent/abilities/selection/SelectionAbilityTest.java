package com.jujin.agent.abilities.selection;

import com.jujin.agent.quant.contract.StockScore;
import com.jujin.agent.quant.factor.AiguAction;
import com.jujin.agent.quant.factor.AiguChannel;
import com.jujin.agent.quant.factor.AiguDecision;
import com.jujin.agent.quant.strategy.AiguSelectionService;
import com.jujin.agent.runtime.core.Sensitivity;
import com.jujin.agent.runtime.core.ToolStatus;
import com.jujin.agent.runtime.tool.AbilityContext;
import com.jujin.agent.runtime.tool.Tool;
import com.jujin.agent.runtime.tool.ToolResult;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class SelectionAbilityTest {

    private static final LocalDate D = LocalDate.of(2026, 10, 30);

    @Test
    void declaresTwoReadTools() {
        var ability = new SelectionAbility(
            (SelectionAbility.SelectionSource) null, (SelectionAbility.ScoreSource) null);
        var tools = ability.toolsFor(AbilityContext.local("CN"));
        assertEquals(2, tools.size());
        assertEquals(List.of("aigu_selection", "batch_score"),
            tools.stream().map(Tool::name).toList());
        for (var t : tools) {
            assertEquals(Sensitivity.READ, t.sensitivity(), t.name());
            assertNotNull(t.whenToUse(), t.name());
            assertEquals("object", t.parametersSchema().get("type"), t.name());
        }
    }

    @Test
    void aiguSelectionFormatsBuyAndRejects() throws Exception {
        var fake = new FakeSelection(selection());
        var tool = tool(fake, FakeScores.ok(), "aigu_selection");

        var r = tool.invoke(Map.of("date", D.toString(), "limit", 5));

        assertEquals(ToolStatus.OK, r.status(), r.text());
        assertTrue(r.text().contains("BUY 2"), r.text());
        assertTrue(r.text().contains("600113"), r.text());
        assertTrue(r.text().contains("R2"), r.text());
        assertTrue(r.text().contains("结构止损"), r.text());
        assertTrue(r.text().contains("AVOID/WATCH 示例"), r.text());
        assertEquals(5, fake.lastLimit);
        assertEquals(D, fake.lastDate);
    }

    @Test
    void aiguSelectionOnlySupportsCn() throws Exception {
        var tool = tool(new FakeSelection(selection()), FakeScores.ok(), "aigu_selection",
            AbilityContext.local("US"));
        var r = tool.invoke(Map.of());
        assertEquals(ToolStatus.FAILED, r.status());
        assertTrue(r.text().contains("只支持 CN"), r.text());
    }

    @Test
    void batchScoreDefaultsToLatestDateAndTopN() throws Exception {
        var fake = FakeScores.ok();
        var tool = tool(new FakeSelection(selection()), fake, "batch_score");

        var r = tool.invoke(Map.of("strategy", "aigu", "topN", 2));

        assertEquals(ToolStatus.OK, r.status(), r.text());
        assertTrue(r.text().contains("2026-11-13"), r.text());
        assertTrue(r.text().contains("#1"), r.text());
        assertTrue(r.text().contains("#2"), r.text());
        assertFalse(r.text().contains("#3"), r.text());
    }

    @Test
    void batchScoreCodeLookupReportsMissing() throws Exception {
        var tool = tool(new FakeSelection(selection()), FakeScores.ok(), "batch_score");
        var r = tool.invoke(Map.of("date", D.toString(), "strategy", "aigu",
            "codes", "600519, sh600000, 000001"));
        assertEquals(ToolStatus.PARTIAL, r.status(), r.text());
        assertTrue(r.text().contains("600519"), r.text());
        assertTrue(r.text().contains("600000"), r.text());
        assertTrue(r.text().contains("000001"), r.text());
    }

    @Test
    void batchScoreRejectsUnknownStrategy() throws Exception {
        var tool = tool(new FakeSelection(selection()), FakeScores.ok(), "batch_score");
        var r = tool.invoke(Map.of("strategy", "nope"));
        assertEquals(ToolStatus.FAILED, r.status());
        assertTrue(r.text().contains("未知策略"), r.text());
    }

    @Test
    void batchScoreReportsMissingBatch() throws Exception {
        var fake = new FakeScores(List.of(), List.of(), null);
        var tool = tool(new FakeSelection(selection()), fake, "batch_score");
        var r = tool.invoke(Map.of());
        assertEquals(ToolStatus.FAILED, r.status());
        assertTrue(r.text().contains("批量评分"), r.text());
    }

    @Test
    void helpersNormalizeCodesAndDates() {
        assertEquals(List.of("600519", "000001"), SelectionAbility.parseCodes("sh600519, 000001.SZ"));
        assertEquals("600519", SelectionAbility.normalizeCode("SH.600519".replace(".", "")));
        assertNull(SelectionAbility.normalizeCode("AAPL"));
        assertEquals(D, SelectionAbility.parseDate("2026-10-30"));
        assertNull(SelectionAbility.parseDate(null));
        assertThrows(IllegalArgumentException.class, () -> SelectionAbility.parseDate("2026/10/30"));
        // 2026-10-31 是周六 → 回退到 10-30（周五）
        assertEquals(D, SelectionAbility.lastTradingDay(LocalDate.of(2026, 10, 31)));
    }

    // ── fakes ──────────────────────────────────────────────

    private static Tool tool(SelectionAbility.SelectionSource sel,
                             SelectionAbility.ScoreSource scores, String name) {
        return tool(sel, scores, name, AbilityContext.local("CN"));
    }

    private static Tool tool(SelectionAbility.SelectionSource sel,
                             SelectionAbility.ScoreSource scores, String name, AbilityContext ctx) {
        return new SelectionAbility(sel, scores).toolsFor(ctx).stream()
            .filter(t -> t.name().equals(name)).findFirst().orElseThrow();
    }

    private static final class FakeSelection implements SelectionAbility.SelectionSource {
        final AiguSelectionService.AiguSelection result;
        LocalDate lastDate;
        int lastLimit;

        FakeSelection(AiguSelectionService.AiguSelection result) { this.result = result; }

        @Override public AiguSelectionService.AiguSelection select(LocalDate date, int limit) {
            lastDate = date; lastLimit = limit;
            return result;
        }
    }

    private static final class FakeScores implements SelectionAbility.ScoreSource {
        final List<StockScore> ranked;
        final List<StockScore> all;
        final LocalDate latest;

        FakeScores(List<StockScore> ranked, List<StockScore> all, LocalDate latest) {
            this.ranked = ranked; this.all = all; this.latest = latest;
        }

        static FakeScores ok() {
            var a = score("600519", "贵州茅台", 72);
            var b = score("600000", "浦发银行", 65);
            var c = score("300750", "宁德时代", 60);
            return new FakeScores(List.of(a, b, c), List.of(a, b, c, score("000001", "平安银行", 40)),
                LocalDate.of(2026, 11, 13));
        }

        @Override public LocalDate latestDate() { return latest; }
        @Override public List<String> strategies() { return List.of("aigu", "momentum", "garp", "value"); }
        @Override public boolean knowsStrategy(String s) { return strategies().contains(s); }

        @Override public List<StockScore> query(LocalDate date, int topN, String strategy) {
            List<StockScore> src = strategy == null ? all : ranked;
            return topN > 0 && src.size() > topN ? src.subList(0, topN) : src;
        }
    }

    private static AiguSelectionService.AiguSelection selection() {
        var buy = new AiguSelectionService.Entry("600113", "浙江东日",
            score("600113", "浙江东日", 71),
            new AiguDecision(AiguAction.BUY, AiguChannel.R2, 75, "阳现确认", List.of(), false, 21.41),
            List.of());
        var buy2 = new AiguSelectionService.Entry("600000", "浦发银行",
            score("600000", "浦发银行", 66),
            new AiguDecision(AiguAction.BUY, AiguChannel.R4, 60, "双底右底确认", List.of(), false, 8.8),
            List.of());
        var avoid = new AiguSelectionService.Entry("300750", "宁德时代",
            score("300750", "宁德时代", 40),
            new AiguDecision(AiguAction.AVOID, AiguChannel.R1, 80, "震荡放量滞涨", List.of(), true, Double.NaN),
            List.of("R1"));
        return new AiguSelectionService.AiguSelection(D,
            new AiguSelectionService.GateContext(D, false, 44, D, 60.0, 0.05),
            5031, 2, 1, 0, 4, List.of(buy, buy2), List.of(avoid));
    }

    private static StockScore score(String code, String name, double aigu) {
        return new StockScore(code, name, "",
            50, 50, 50, 50, 60, 55, 50, aigu, 50,
            40, 10, 20, 0, 0, 0, 0, 0);
    }
}
