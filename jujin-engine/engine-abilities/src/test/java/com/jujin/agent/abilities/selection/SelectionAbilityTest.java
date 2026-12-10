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
import com.jujin.agent.storage.port.MarketCapPort;
import com.jujin.agent.storage.port.SectorPerfPort;
import com.jujin.agent.storage.port.SnapshotRow;
import com.jujin.agent.storage.port.StockClassificationPort;
import com.jujin.agent.storage.port.ValuationRecord;
import com.jujin.agent.storage.port.ValuationSnapshotPort;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class SelectionAbilityTest {

    private static final LocalDate D = LocalDate.of(2026, 10, 30);

    @Test
    void declaresSixReadTools() {
        var ability = new SelectionAbility(
            (SelectionAbility.SelectionSource) null, (com.jujin.agent.quant.selection.ScoreSource) null);
        var tools = ability.toolsFor(AbilityContext.local("CN"));
        assertEquals(6, tools.size());
        assertEquals(List.of("aigu_selection", "screen_stocks",
                "list_sectors", "sector_stocks", "sector_overview", "sector_trend"),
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
    void screenWithoutCodesRanksByStrategy() throws Exception {
        var fake = FakeScores.ok();
        var tool = tool(new FakeSelection(selection()), fake, "screen_stocks");

        var r = tool.invoke(Map.of("sortBy", "aigu", "limit", 2));

        assertEquals(ToolStatus.OK, r.status(), r.text());
        assertTrue(r.text().contains("2026-11-13"), r.text());
        assertTrue(r.text().contains("#1"), r.text());
        assertTrue(r.text().contains("#2"), r.text());
        assertFalse(r.text().contains("#3"), r.text());
    }

    @Test
    void screenCodeLookupReportsMissing() throws Exception {
        var tool = tool(new FakeSelection(selection()), FakeScores.ok(), "screen_stocks");
        var r = tool.invoke(Map.of("date", D.toString(), "strategy", "aigu",
            "codes", List.of("600519", "sh600000", "000001")));
        assertEquals(ToolStatus.PARTIAL, r.status(), r.text());
        assertTrue(r.text().contains("600519"), r.text());
        assertTrue(r.text().contains("600000"), r.text());
        assertTrue(r.text().contains("000001"), r.text());
    }

    @Test
    void screenCodeLookupRejectsUnknownStrategy() throws Exception {
        var tool = tool(new FakeSelection(selection()), FakeScores.ok(), "screen_stocks");
        var r = tool.invoke(Map.of("codes", List.of("600519"), "strategy", "nope"));
        assertEquals(ToolStatus.FAILED, r.status());
        assertTrue(r.text().contains("未知策略"), r.text());
    }

    @Test
    void screenReportsMissingBatch() throws Exception {
        var fake = new FakeScores(List.of(), List.of(), null);
        var tool = tool(new FakeSelection(selection()), fake, "screen_stocks");
        var r = tool.invoke(Map.of());
        assertEquals(ToolStatus.FAILED, r.status());
        assertTrue(r.text().contains("批量评分"), r.text());
    }

    @Test
    void sectorOverviewValuationModeShowsMedianAndExtremes() throws Exception {
        var c = new FakeClassification();
        c.add("600519", "贵州茅台", "白酒");
        c.add("000858", "五粮液", "白酒");
        var snapshot = new ValuationSnapshotPort.Snapshot(D, Map.of(
            "600519", new ValuationRecord(D, bd(20), bd(7), bd(9), bd(20), bd(2.5e12)),
            "000858", new ValuationRecord(D, bd(30), bd(10), bd(12), bd(20), bd(5e11))));
        var ability = new SelectionAbility(new FakeSelection(selection()),
            new FakeScores(overviewScores(), overviewScores(), D), null, c, null, null,
            date -> Optional.of(snapshot));
        var tool = ability.toolsFor(AbilityContext.local("CN")).stream()
            .filter(t -> t.name().equals("sector_overview")).findFirst().orElseThrow();

        var r = tool.invoke(Map.of("view", "valuation", "kind", "industry",
            "name", "白酒", "limit", 2));

        assertEquals(ToolStatus.OK, r.status(), r.text());
        assertTrue(r.text().contains("行业估值：白酒"), r.text());
        assertTrue(r.text().contains("PE 中位 25.00（20.00~30.00）"), r.text());
        assertTrue(r.text().contains("PE 最低"), r.text());
        assertTrue(r.text().contains("600519"), r.text());
        assertTrue(r.text().contains("000858"), r.text());
    }

    @Test
    void screenAppliesScoreStAndBoardFilters() throws Exception {
        var a = scoreFull("600519", "贵州茅台", 72, 60, 65, 70, 62, 68, 66);
        var gem = scoreFull("300750", "宁德时代", 70, 65, 64, 60, 65, 66, 60);
        var st = scoreFull("600000", "ST浦发", 80, 65, 65, 65, 65, 65, 65);
        var low = scoreFull("000001", "平安银行", 40, 40, 40, 40, 40, 40, 40);
        var universe = new FakeUniverse(Map.of(
            "600519", row("600519", false, true, true),
            "300750", row("300750", false, true, true),
            "600000", row("600000", true, true, true),
            "000001", row("000001", false, true, true)));
        var tool = screenTool(List.of(a, gem, st, low), universe);

        var r = tool.invoke(Map.of("date", D.toString(),
            "minAigu", 60, "minMomentum", 55, "board", "主板"));

        assertEquals(ToolStatus.OK, r.status(), r.text());
        assertTrue(r.text().contains("600519"), r.text());
        assertFalse(r.text().contains("300750"), "创业板应被板块条件排除：" + r.text());
        assertFalse(r.text().contains("600000"), "ST 应被排除：" + r.text());
        assertFalse(r.text().contains("000001"), "低分应被阈值排除：" + r.text());
        assertTrue(r.text().contains("命中 1 只"), r.text());
    }

    @Test
    void screenSortsByRequestedDimensionAndLimits() throws Exception {
        var slow = scoreFull("600000", "浦发银行", 70, 50, 50, 50, 50, 50, 50);
        var fast = scoreFull("600519", "贵州茅台", 70, 90, 50, 50, 50, 50, 50);
        var tool = screenTool(List.of(slow, fast), new FakeUniverse(Map.of()));

        var r = tool.invoke(Map.of("date", D.toString(), "sortBy", "momentum", "limit", 1));

        assertEquals(ToolStatus.OK, r.status(), r.text());
        int fastIdx = r.text().indexOf("600519");
        int slowIdx = r.text().indexOf("600000");
        assertTrue(fastIdx >= 0, r.text());
        assertTrue(slowIdx < 0 || fastIdx < slowIdx, "动量高的应排前面：" + r.text());
        assertTrue(r.text().contains("limit 只截断清单"), r.text());
    }

    @Test
    void screenFallsBackToNameWhenSnapshotMissing() throws Exception {
        var st = scoreFull("600000", "ST浦发", 80, 60, 60, 60, 60, 60, 60);
        var ok = scoreFull("600519", "贵州茅台", 70, 60, 60, 60, 60, 60, 60);
        var tool = screenTool(List.of(st, ok), new FakeUniverse(null));

        var r = tool.invoke(Map.of("date", D.toString(), "minAigu", 60));

        assertEquals(ToolStatus.OK, r.status(), r.text());
        assertTrue(r.text().contains("600519"), r.text());
        assertFalse(r.text().contains("600000"), "无快照时 ST 按名称排除：" + r.text());
        assertTrue(r.text().contains("无当日宇宙快照"), r.text());
    }

    @Test
    void screenRequiresLiquidityOnlyWithSnapshot() throws Exception {
        var tool = screenTool(List.of(scoreFull("600519", "贵州茅台", 70, 60, 60, 60, 60, 60, 60)),
            new FakeUniverse(null));
        var r = tool.invoke(Map.of("date", D.toString(), "requireLiquid", true));
        assertEquals(ToolStatus.FAILED, r.status(), r.text());
        assertTrue(r.text().contains("无法校验流动性"), r.text());
    }

    @Test
    void screenNoMatchStillReportsFunnel() throws Exception {
        var tool = screenTool(List.of(scoreFull("600519", "贵州茅台", 70, 60, 60, 60, 60, 60, 60)),
            new FakeUniverse(Map.of("600519", row("600519", false, true, true))));
        var r = tool.invoke(Map.of("date", D.toString(), "minAigu", 99));
        assertEquals(ToolStatus.OK, r.status(), r.text());
        assertTrue(r.text().contains("没有满足条件"), r.text());
        assertTrue(r.text().contains("命中 0 只"), r.text());
        assertTrue(r.text().contains("评分池"), r.text());
    }

    @Test
    void screenRejectsUnknownBoardAndOnlySupportsCn() throws Exception {
        var scores = List.of(scoreFull("600519", "贵州茅台", 70, 60, 60, 60, 60, 60, 60));
        var bad = screenTool(scores, new FakeUniverse(Map.of()));
        assertEquals(ToolStatus.FAILED,
            bad.invoke(Map.of("date", D.toString(), "board", "港股")).status());

        var us = new SelectionAbility(
            new FakeSelection(selection()), new FakeScores(scores, scores, D), null)
            .toolsFor(AbilityContext.local("US")).stream()
            .filter(t -> t.name().equals("screen_stocks")).findFirst().orElseThrow();
        var r = us.invoke(Map.of("date", D.toString()));
        assertEquals(ToolStatus.FAILED, r.status());
        assertTrue(r.text().contains("只支持 CN"), r.text());
    }

    @Test
    void screenFiltersByIndustryAndConcept() throws Exception {
        var all = List.of(
            scoreFull("600519", "贵州茅台", 80, 60, 60, 60, 60, 60, 60),
            scoreFull("000001", "平安银行", 60, 60, 60, 60, 60, 60, 60),
            scoreFull("600000", "浦发银行", 70, 60, 60, 60, 60, 60, 60),
            scoreFull("300750", "宁德时代", 75, 60, 60, 60, 60, 60, 60));
        var tool = screenTool(all, new FakeUniverse(Map.of()), classification());

        var r = tool.invoke(Map.of("date", D.toString(), "industry", "银行", "limit", 10));

        assertEquals(ToolStatus.OK, r.status(), r.text());
        assertTrue(r.text().contains("000001"), r.text());
        assertTrue(r.text().contains("600000"), r.text());
        assertFalse(r.text().contains("600519"), "非银行应被行业条件排除：" + r.text());
        assertTrue(r.text().contains("行业含银行"), r.text());

        var concept = tool.invoke(Map.of("date", D.toString(), "concept", "白酒", "limit", 10));
        assertEquals(ToolStatus.OK, concept.status(), concept.text());
        assertTrue(concept.text().contains("600519"), concept.text());
        assertFalse(concept.text().contains("000001"), concept.text());
    }

    @Test
    void screenRejectsUnknownIndustry() throws Exception {
        var tool = screenTool(List.of(scoreFull("600519", "贵州茅台", 80, 60, 60, 60, 60, 60, 60)),
            new FakeUniverse(Map.of()), classification());
        var r = tool.invoke(Map.of("date", D.toString(), "industry", "半导体"));
        assertEquals(ToolStatus.FAILED, r.status(), r.text());
        assertTrue(r.text().contains("未找到行业"), r.text());
        assertTrue(r.text().contains("list_sectors"), r.text());
    }

    @Test
    void listSectorsListsCountsAndFilters() throws Exception {
        var tool = toolWithClassification(classification(), "list_sectors");

        var r = tool.invoke(Map.of("kind", "all", "query", "银行", "limit", 10));

        assertEquals(ToolStatus.OK, r.status(), r.text());
        assertTrue(r.text().contains("银行Ⅱ 3"), r.text());
        assertTrue(r.text().contains("匹配「银行」1 个"), r.text());
        assertTrue(r.text().contains("概念（共 4 个"), r.text());
        assertTrue(r.text().contains("没有匹配项"), r.text());
    }

    @Test
    void sectorStocksSortsMembersAndMarksUnscored() throws Exception {
        var all = List.of(
            scoreFull("000001", "平安银行", 60, 60, 60, 60, 60, 60, 60),
            scoreFull("600000", "浦发银行", 70, 60, 60, 60, 60, 60, 60),
            scoreFull("600519", "贵州茅台", 80, 60, 60, 60, 60, 60, 60));
        var tool = toolWithClassification(classification(), "sector_stocks", all);

        var r = tool.invoke(Map.of("kind", "industry", "name", "银行",
            "date", D.toString(), "sortBy", "aigu", "limit", 10));

        assertEquals(ToolStatus.OK, r.status(), r.text());
        assertTrue(r.text().contains("成分 3 只"), r.text());
        // 600000 aigu 70 > 000001 aigu 60；601398 无评分排最后
        int p600000 = r.text().indexOf("600000");
        int p000001 = r.text().indexOf("000001");
        int p601398 = r.text().indexOf("601398");
        assertTrue(p600000 >= 0 && p000001 > p600000, r.text());
        assertTrue(p601398 > p000001, r.text());
        assertTrue(r.text().contains("无当日评分"), r.text());
        assertFalse(r.text().contains("600519"), r.text());
    }

    @Test
    void sectorStocksRejectsUnknownSector() throws Exception {
        var tool = toolWithClassification(classification(), "sector_stocks",
            List.of(scoreFull("600519", "贵州茅台", 80, 60, 60, 60, 60, 60, 60)));
        var r = tool.invoke(Map.of("kind", "industry", "name", "半导体"));
        assertEquals(ToolStatus.FAILED, r.status(), r.text());
        assertTrue(r.text().contains("未找到行业"), r.text());
    }

    @Test
    void sectorOverviewRanksIndustriesByWindowReturn() throws Exception {
        var scores = overviewScores();
        var tool = overviewTool(scores, perf(D));

        var r = tool.invoke(Map.of("kind", "industry", "limit", 5, "minMembers", 0));

        assertEquals(ToolStatus.OK, r.status(), r.text());
        assertTrue(r.text().contains("板块强度排行"), r.text());
        int battery = r.text().indexOf("电池");
        int baijiu = r.text().indexOf("白酒");
        int bank = r.text().indexOf("银行Ⅱ");
        assertTrue(battery >= 0 && baijiu > battery && bank > baijiu,
            "按窗口收益应为 电池 > 白酒 > 银行Ⅱ：" + r.text());
        assertTrue(r.text().contains("全市场 20 日等权"), r.text());
    }

    @Test
    void sectorOverviewDetailShowsDistributionAndScores() throws Exception {
        var tool = overviewTool(overviewScores(), perf(D));

        var r = tool.invoke(Map.of("kind", "industry", "name", "银行", "limit", 5));

        assertEquals(ToolStatus.OK, r.status(), r.text());
        assertTrue(r.text().contains("行业画像：银行"), r.text());
        assertTrue(r.text().contains("上涨 1 / 下跌 1 / 平盘 1"), r.text());
        assertTrue(r.text().contains("涨跌分布"), r.text());
        assertTrue(r.text().contains("估值：估值分中位"), r.text());
        assertTrue(r.text().contains("评分前 3"), r.text());
        assertTrue(r.text().contains("领涨"), r.text());
    }

    @Test
    void sectorOverviewFailsWithoutSnapshotWindow() throws Exception {
        var tool = overviewTool(overviewScores(), null);
        var r = tool.invoke(Map.of("kind", "industry"));
        assertEquals(ToolStatus.FAILED, r.status(), r.text());
        assertTrue(r.text().contains("没有足够的行情快照"), r.text());
    }

    @Test
    void sectorOverviewSupportsMcapWeighting() throws Exception {
        var caps = new FakeCaps(Map.of("000001", 100.0, "601398", 900.0));
        var tool = overviewTool(overviewScores(), perf(D), caps);

        var r = tool.invoke(Map.of("kind", "industry", "name", "银行",
            "windows", "20", "weighting", "mcap", "limit", 5));

        assertEquals(ToolStatus.OK, r.status(), r.text());
        assertTrue(r.text().contains("加权：市值加权"), r.text());
        assertTrue(r.text().contains("覆盖 2/3"), r.text());
        // 000001 +5% 权重 100；601398 +2% 权重 900 → 2.3%
        assertTrue(r.text().contains("20 日：市值加权 +2.3%"), r.text());
    }

    @Test
    void sectorTrendShowsDailySeriesAndPeerRank() throws Exception {
        var tool = new SelectionAbility(new FakeSelection(selection()),
            new FakeScores(overviewScores(), overviewScores(), D), null, classification(),
            new FakePerf(perf(D)))
            .toolsFor(AbilityContext.local("CN")).stream()
            .filter(t -> t.name().equals("sector_trend")).findFirst().orElseThrow();

        var r = tool.invoke(Map.of("kind", "industry", "name", "银行",
            "days", 20, "limit", 5));

        assertEquals(ToolStatus.OK, r.status(), r.text());
        assertTrue(r.text().contains("板块时间序列：银行"), r.text());
        assertTrue(r.text().contains("多窗口：1日"), r.text());
        assertTrue(r.text().contains("同类"), r.text());
        assertTrue(r.text().contains("逐日（最近 5 个交易日）"), r.text());
        assertTrue(r.text().contains("累计"), r.text());
        assertTrue(r.text().contains("超额(板块-全市场)"), r.text());

        var industryNeutral = tool.invoke(Map.of("kind", "industry", "name", "银行",
            "days", 20, "neutralize", "industry"));
        assertEquals(ToolStatus.OK, industryNeutral.status(), industryNeutral.text());
        assertTrue(industryNeutral.text().contains("行业板块不做行业中性，已忽略"),
            industryNeutral.text());
    }

    @Test
    void sectorNeutralizationAppliesToConcepts() throws Exception {
        var tool = overviewTool(overviewScores(), perf(D));
        var r = tool.invoke(Map.of("kind", "concept", "name", "大盘蓝筹",
            "windows", "20", "neutralize", "industry"));

        assertEquals(ToolStatus.OK, r.status(), r.text());
        assertTrue(r.text().contains("行业中性"), r.text());
        assertTrue(r.text().contains("20 日：等权"), r.text());
        assertFalse(r.text().contains("（全市场 "), "中性化后不应再与全市场比较：" + r.text());
        assertFalse(r.text().contains("｜超额"), "中性化后不显示相对全市场的超额：" + r.text());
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
                             com.jujin.agent.quant.selection.ScoreSource scores, String name) {
        return tool(sel, scores, name, AbilityContext.local("CN"));
    }

    private static Tool tool(SelectionAbility.SelectionSource sel,
                             com.jujin.agent.quant.selection.ScoreSource scores, String name, AbilityContext ctx) {
        return new SelectionAbility(sel, scores).toolsFor(ctx).stream()
            .filter(t -> t.name().equals(name)).findFirst().orElseThrow();
    }

    private static Tool screenTool(List<StockScore> all, com.jujin.agent.quant.selection.UniverseSource universe) {
        return screenTool(all, universe, null);
    }

    private static Tool screenTool(List<StockScore> all, com.jujin.agent.quant.selection.UniverseSource universe,
                                   StockClassificationPort classification) {
        return new SelectionAbility(new FakeSelection(selection()),
            new FakeScores(all, all, D), universe, classification)
            .toolsFor(AbilityContext.local("CN")).stream()
            .filter(t -> t.name().equals("screen_stocks")).findFirst().orElseThrow();
    }

    private static Tool toolWithClassification(StockClassificationPort classification, String name) {
        return toolWithClassification(classification, name, List.of());
    }

    private static Tool toolWithClassification(StockClassificationPort classification, String name,
                                               List<StockScore> all) {
        return new SelectionAbility(new FakeSelection(selection()),
            new FakeScores(all, all, D), null, classification)
            .toolsFor(AbilityContext.local("CN")).stream()
            .filter(t -> t.name().equals(name)).findFirst().orElseThrow();
    }

    private static FakeClassification classification() {
        var c = new FakeClassification();
        c.add("600519", "贵州茅台", "白酒", "白酒概念", "大盘蓝筹");
        c.add("000001", "平安银行", "银行Ⅱ", "融资融券");
        c.add("600000", "浦发银行", "银行Ⅱ", "融资融券");
        c.add("601398", "工商银行", "银行Ⅱ", "融资融券", "大盘蓝筹");
        c.add("300750", "宁德时代", "电池", "锂电池概念");
        return c;
    }

    private static List<StockScore> overviewScores() {
        return List.of(
            scoreFull("600519", "贵州茅台", 70, 60, 60, 60, 60, 60, 80),
            scoreFull("000001", "平安银行", 60, 60, 60, 60, 60, 60, 50),
            scoreFull("600000", "浦发银行", 70, 60, 60, 60, 60, 60, 60),
            scoreFull("601398", "工商银行", 50, 60, 60, 60, 60, 60, 70),
            scoreFull("300750", "宁德时代", 80, 60, 60, 60, 60, 60, 40));
    }

    private static SectorPerfPort.Result perf(LocalDate end) {
        return new SectorPerfPort.Result(
            new SectorPerfPort.Window(end.minusDays(20), end),
            Map.of(
                "600519", new SectorPerfPort.Perf(0.02, 0.10),
                "000001", new SectorPerfPort.Perf(-0.01, 0.05),
                "600000", new SectorPerfPort.Perf(0.03, 0.08),
                "601398", new SectorPerfPort.Perf(0.00, 0.02),
                "300750", new SectorPerfPort.Perf(0.04, 0.12)),
            20);
    }

    private static Tool overviewTool(List<StockScore> scores, SectorPerfPort.Result result) {
        return overviewTool(scores, result, null);
    }

    private static Tool overviewTool(List<StockScore> scores, SectorPerfPort.Result result,
                                     MarketCapPort caps) {
        return new SelectionAbility(new FakeSelection(selection()),
            new FakeScores(scores, scores, D), null, classification(),
            new FakePerf(result), caps)
            .toolsFor(AbilityContext.local("CN")).stream()
            .filter(t -> t.name().equals("sector_overview")).findFirst().orElseThrow();
    }

    private static BigDecimal bd(double v) { return BigDecimal.valueOf(v); }

    private static StockScore scoreFull(String code, String name, double aigu, double momentum,
                                        double garp, double value, double tech,
                                        double fund, double valuation) {
        return new StockScore(code, name, "", tech, fund, 50, 50, value, momentum, garp,
            aigu, valuation, 40, 10, 20, 0, 0, 0, 0, 0);
    }

    private static SnapshotRow row(String code, boolean st, boolean tradeable, boolean liquid) {
        return new SnapshotRow(code, D, st, tradeable, liquid,
            10, 10, 10, 10, 1000, 10_000);
    }

    private static final class FakeUniverse implements com.jujin.agent.quant.selection.UniverseSource {
        final Map<String, SnapshotRow> rows;

        FakeUniverse(Map<String, SnapshotRow> rows) { this.rows = rows; }

        @Override public Map<String, SnapshotRow> snapshot(LocalDate date) { return rows; }
    }

    private static final class FakeClassification implements StockClassificationPort {
        private final Map<String, Member> byCode = new LinkedHashMap<>();
        private final Map<String, List<Member>> industries = new LinkedHashMap<>();
        private final Map<String, List<Member>> concepts = new LinkedHashMap<>();

        void add(String code, String name, String industry, String... tags) {
            var m = new Member(code, name, industry);
            byCode.put(code, m);
            industries.computeIfAbsent(industry, k -> new ArrayList<>()).add(m);
            for (String t : tags) concepts.computeIfAbsent(t, k -> new ArrayList<>()).add(m);
        }

        private Map<String, List<Member>> index(Kind kind) {
            return kind == Kind.INDUSTRY ? industries : concepts;
        }

        @Override public boolean isEmpty() { return byCode.isEmpty(); }
        @Override public int size() { return byCode.size(); }

        @Override public List<Sector> sectors(Kind kind) {
            var out = new ArrayList<Sector>();
            index(kind).forEach((k, v) -> out.add(new Sector(k, v.size())));
            out.sort(Comparator.comparingInt(Sector::count).reversed().thenComparing(Sector::name));
            return out;
        }

        @Override public List<Sector> search(Kind kind, String query, int limit) {
            String q = query == null ? "" : query.toLowerCase();
            var out = new ArrayList<Sector>();
            for (var s : sectors(kind)) {
                if (!q.isEmpty() && !s.name().toLowerCase().contains(q)) continue;
                out.add(s);
                if (limit > 0 && out.size() >= limit) break;
            }
            return out;
        }

        @Override public List<Member> match(Kind kind, String query) {
            if (query == null || query.isBlank()) return List.of();
            var exact = index(kind).get(query);
            if (exact != null) return exact;
            var out = new LinkedHashMap<String, Member>();
            for (var e : index(kind).entrySet()) {
                if (!e.getKey().contains(query)) continue;
                for (var m : e.getValue()) out.put(m.code(), m);
            }
            var list = new ArrayList<>(out.values());
            list.sort(Comparator.comparing(Member::code));
            return list;
        }

        @Override public Set<String> codes(Kind kind, String query) {
            var out = new LinkedHashSet<String>();
            for (var m : match(kind, query)) out.add(m.code());
            return out;
        }

        @Override public Optional<Member> of(String code) {
            return Optional.ofNullable(byCode.get(code));
        }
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

    private static final class FakeCaps implements MarketCapPort {
        final Map<String, Double> byCode;

        FakeCaps(Map<String, Double> byCode) { this.byCode = byCode; }

        @Override public Optional<Caps> marketCaps(LocalDate dateOrNull) {
            return byCode.isEmpty() ? Optional.empty() : Optional.of(new Caps(D, byCode));
        }
    }

    private static final class FakePerf implements SectorPerfPort {
        final Result result;
        final History history;

        FakePerf(Result result) {
            this.result = result;
            this.history = result == null ? null : toHistory(result);
        }

        @Override public Optional<Result> compute(LocalDate endOrNull, int windowDays) {
            return Optional.ofNullable(result);
        }

        @Override public Optional<History> history(LocalDate endOrNull, int maxDays) {
            return Optional.ofNullable(history);
        }

        /** 构造一段"前 N-1 天 0 收益、最后一天=latest、累计=window"的曲线，够测试多窗口用。 */
        private static History toHistory(Result r) {
            int days = r.days();
            var dates = new ArrayList<LocalDate>();
            for (int i = 1; i <= days; i++) dates.add(r.window().start().plusDays(i));
            var index = new LinkedHashMap<String, Integer>();
            for (String code : r.perf().keySet()) index.put(code, index.size());
            double[][] returns = new double[days][index.size()];
            for (var e : index.entrySet()) {
                var p = r.perf().get(e.getKey());
                int col = e.getValue();
                if (p == null) continue;
                if (p.latestChange() != null) returns[days - 1][col] = p.latestChange();
                if (p.windowReturn() != null && days > 1) {
                    double last = p.latestChange() == null ? 1 : 1 + p.latestChange();
                    returns[0][col] = (1 + p.windowReturn()) / last - 1;
                }
            }
            return new History(r.window().start(), List.copyOf(dates), Map.copyOf(index), returns);
        }
    }

    private static final class FakeScores implements com.jujin.agent.quant.selection.ScoreSource {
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

        @Override public LocalDate latestDateOnOrBefore(LocalDate date) {
            return latest != null && (date == null || !latest.isAfter(date)) ? latest : null;
        }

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
