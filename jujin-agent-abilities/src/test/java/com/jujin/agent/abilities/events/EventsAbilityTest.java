package com.jujin.agent.abilities.events;

import com.jujin.agent.market.collect.EventBackfillService;
import com.jujin.agent.runtime.core.Sensitivity;
import com.jujin.agent.runtime.core.ToolStatus;
import com.jujin.agent.runtime.tool.AbilityContext;
import com.jujin.agent.runtime.tool.Tool;
import com.jujin.agent.storage.DatedLine;
import com.jujin.agent.storage.port.AnnouncementPort;
import com.jujin.agent.storage.port.EventCoveragePort;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class EventsAbilityTest {

    private static final LocalDate D1 = LocalDate.of(2026, 11, 20);
    private static final LocalDate D2 = LocalDate.of(2026, 11, 24);

    @Test
    void declaresResearchToolsWithWriteOnlyOnRefresh() {
        var tools = ability().toolsFor(AbilityContext.local("CN"));
        assertEquals(List.of("stock_event_research", "sector_event_research",
                "event_coverage", "refresh_events"),
            tools.stream().map(Tool::name).toList());
        for (var t : tools) {
            assertEquals(t.name().equals("refresh_events") ? Sensitivity.WRITE : Sensitivity.READ,
                t.sensitivity(), t.name());
            assertNotNull(t.whenToUse(), t.name());
        }
    }

    @Test
    void stockEventsMergesAnnouncementsAndNewsByDate() throws Exception {
        var r = tool("stock_event_research").invoke(Map.of("code", "600519", "days", 30));

        assertEquals(ToolStatus.OK, r.status(), r.text());
        assertTrue(r.text().contains("事件时间线：600519"), r.text());
        assertTrue(r.text().contains("2026-11-24 [公告] 分红公告"), r.text());
        assertTrue(r.text().contains("2026-11-20 [新闻] 茅台新闻"), r.text());
        assertTrue(r.text().contains("公告 1 条 / 新闻 1 条"), r.text());
    }

    @Test
    void coverageShowsCountsAndBackfillStatus() throws Exception {
        var r = tool("event_coverage").invoke(Map.of());

        assertEquals(ToolStatus.OK, r.status(), r.text());
        assertTrue(r.text().contains("公告：100 条｜10 只股票"), r.text());
        assertTrue(r.text().contains("新闻：200 条｜20 只股票"), r.text());
        assertTrue(r.text().contains("回填：未运行"), r.text());
    }

    @Test
    void refreshStartsBackfillAndEchoesOptions() throws Exception {
        var fake = new FakeSource();
        var r = new EventsAbility(fake, null).toolsFor(AbilityContext.local("CN")).stream()
            .filter(t -> t.name().equals("refresh_events")).findFirst().orElseThrow()
            .invoke(Map.of("from", "2026-11-01", "to", "2026-11-24", "news", true, "newsLimit", 200));

        assertEquals(ToolStatus.OK, r.status(), r.text());
        assertTrue(r.text().contains("事件回填已启动"), r.text());
        assertNotNull(fake.lastOptions);
        assertTrue(fake.lastOptions.announcements());
        assertTrue(fake.lastOptions.news());
        assertEquals(200, fake.lastOptions.newsLimit());
    }

    @Test
    void sectorImpactAggregatesMemberEvents() throws Exception {
        var fake = new FakeSource();
        var ability = new EventsAbility(fake, null, fakeKlines(), classification());
        var r = ability.toolsFor(AbilityContext.local("CN")).stream()
            .filter(t -> t.name().equals("sector_event_research")).findFirst().orElseThrow()
            .invoke(Map.of("kind", "industry", "name", "白酒", "days", 365,
                "eventKind", "announcement", "limit", 5));

        assertEquals(ToolStatus.OK, r.status(), r.text());
        assertTrue(r.text().contains("行业事件影响：白酒"), r.text());
        assertTrue(r.text().contains("分类汇总"), r.text());
        assertTrue(r.text().contains("分红"), r.text());
        assertTrue(r.text().contains("600519"), r.text());
        assertTrue(r.text().contains("000858"), r.text());
    }

    @Test
    void stockEventResearchImpactModeRunsEventStudy() throws Exception {
        var fake = new FakeSource();
        var ability = new EventsAbility(fake, null, fakeKlines(), classification());
        var r = ability.toolsFor(AbilityContext.local("CN")).stream()
            .filter(t -> t.name().equals("stock_event_research")).findFirst().orElseThrow()
            .invoke(Map.of("code", "600519", "mode", "impact",
                "eventKind", "announcement", "days", 365));

        assertEquals(ToolStatus.OK, r.status(), r.text());
        assertTrue(r.text().contains("事件影响回看：600519"), r.text());
        assertTrue(r.text().contains("分类汇总"), r.text());
        assertTrue(r.text().contains("分红"), r.text());
    }

    @Test
    void emptyTimelineSuggestsCoverageCheck() throws Exception {
        var fake = new FakeSource();
        fake.announcements = List.of();
        fake.news = List.of();
        var r = new EventsAbility(fake, null).toolsFor(AbilityContext.local("CN")).stream()
            .filter(t -> t.name().equals("stock_event_research")).findFirst().orElseThrow()
            .invoke(Map.of("code", "600519"));
        assertEquals(ToolStatus.OK, r.status(), r.text());
        assertTrue(r.text().contains("event_coverage"), r.text());
    }

    // ── fakes ──────────────────────────────────────────────

    private static EventsAbility ability() { return new EventsAbility(new FakeSource(), null); }

    private static Tool tool(String name) {
        return ability().toolsFor(AbilityContext.local("CN")).stream()
            .filter(t -> t.name().equals(name)).findFirst().orElseThrow();
    }

    private static com.jujin.agent.storage.port.StockClassificationPort classification() {
        var c = new FakeClassification();
        c.add("600519", "贵州茅台", "白酒");
        c.add("000858", "五粮液", "白酒");
        return c;
    }

    private static com.jujin.agent.storage.port.KlineReadPort fakeKlines() {
        var bars = new java.util.ArrayList<com.jujin.agent.storage.KLineBar>();
        var d0 = LocalDate.of(2026, 1, 1);
        for (int i = 0; i < 450; i++) {
            double close = 100 + i * 0.1;
            var c = java.math.BigDecimal.valueOf(close);
            final LocalDate d = d0.plusDays(i);
            bars.add(new com.jujin.agent.storage.KLineBar() {
                @Override public LocalDate date() { return d; }
                @Override public java.math.BigDecimal open() { return c; }
                @Override public java.math.BigDecimal high() { return c; }
                @Override public java.math.BigDecimal low() { return c; }
                @Override public java.math.BigDecimal close() { return c; }
                @Override public long volume() { return 1000; }
            });
        }
        return new com.jujin.agent.storage.port.KlineReadPort() {
            @Override public List<com.jujin.agent.storage.KLineBar> query(String code,
                    com.jujin.agent.storage.Market market,
                    com.jujin.agent.storage.model.KlinePeriod period,
                    LocalDate from, LocalDate to) {
                return bars;
            }
            @Override public List<com.jujin.agent.storage.KLineBar> queryRaw(String code,
                    com.jujin.agent.storage.Market market,
                    com.jujin.agent.storage.model.KlinePeriod period,
                    LocalDate from, LocalDate to) {
                return bars;
            }
            @Override public List<com.jujin.agent.storage.KLineBar> queryIndex(String code,
                    com.jujin.agent.storage.Market market,
                    com.jujin.agent.storage.model.KlinePeriod period,
                    LocalDate from, LocalDate to) {
                return bars;
            }
            @Override public java.util.Optional<LocalDate> latestDate(String code,
                    com.jujin.agent.storage.Market market,
                    com.jujin.agent.storage.model.KlinePeriod period) {
                return java.util.Optional.of(bars.get(bars.size() - 1).date());
            }
            @Override public java.util.Optional<LocalDate> earliestDate(String code,
                    com.jujin.agent.storage.Market market,
                    com.jujin.agent.storage.model.KlinePeriod period) {
                return java.util.Optional.of(bars.get(0).date());
            }
            @Override public long count(String code, com.jujin.agent.storage.Market market,
                                        com.jujin.agent.storage.model.KlinePeriod period) {
                return bars.size();
            }
        };
    }

    private static final class FakeClassification
            implements com.jujin.agent.storage.port.StockClassificationPort {
        private final java.util.Map<String, Member> byCode = new java.util.LinkedHashMap<>();
        private final java.util.Map<String, List<Member>> industries = new java.util.LinkedHashMap<>();

        void add(String code, String name, String industry) {
            var m = new Member(code, name, industry);
            byCode.put(code, m);
            industries.computeIfAbsent(industry, k -> new java.util.ArrayList<>()).add(m);
        }

        @Override public boolean isEmpty() { return byCode.isEmpty(); }
        @Override public int size() { return byCode.size(); }
        @Override public List<Sector> sectors(Kind kind) {
            if (kind == Kind.CONCEPT) return List.of();
            var out = new java.util.ArrayList<Sector>();
            industries.forEach((k, v) -> out.add(new Sector(k, v.size())));
            return out;
        }
        @Override public List<Sector> search(Kind kind, String query, int limit) {
            return sectors(kind);
        }
        @Override public List<Member> match(Kind kind, String query) {
            return kind == Kind.INDUSTRY ? industries.getOrDefault(query, List.of()) : List.of();
        }
        @Override public java.util.Set<String> codes(Kind kind, String query) {
            var out = new java.util.LinkedHashSet<String>();
            for (var m : match(kind, query)) out.add(m.code());
            return out;
        }
        @Override public java.util.Optional<Member> of(String code) {
            return java.util.Optional.ofNullable(byCode.get(code));
        }
    }

    private static final class FakeSource implements EventsAbility.EventSource {
        List<AnnouncementPort.Item> announcements = List.of(
            new AnnouncementPort.Item(D2, "分红公告", "利润分配"));
        List<DatedLine> news = List.of(
            new DatedLine(D1, "茅台新闻 — 公司召开业绩说明会"));
        EventBackfillService.Options lastOptions;

        @Override public EventCoveragePort.Coverage coverage(String table) {
            return table.equals("announcements")
                ? new EventCoveragePort.Coverage(100, 10, D1.minusDays(30), D2)
                : new EventCoveragePort.Coverage(200, 20, D1.minusDays(30), D2);
        }

        @Override public List<AnnouncementPort.Item> announcements(String code,
                                                                   LocalDate since,
                                                                   LocalDate asOf) {
            return announcements;
        }

        @Override public List<DatedLine> news(String code) { return news; }

        @Override public EventBackfillService.Progress status() {
            return new EventBackfillService.Progress(false, "idle", 0, "尚未运行",
                null, null, 0, 0, null);
        }

        @Override public EventBackfillService.Progress start(EventBackfillService.Options o) {
            lastOptions = o;
            return new EventBackfillService.Progress(true, "starting", 0, "准备开始",
                o.from(), o.to(), 0, 0, "now");
        }
    }
}
