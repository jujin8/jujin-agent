package com.jujin.agent.abilities.events;

import com.jujin.agent.market.collect.EventBackfillService;
import com.jujin.agent.runtime.core.Sensitivity;
import com.jujin.agent.runtime.core.ToolStatus;
import com.jujin.agent.runtime.tool.AbilityContext;
import com.jujin.agent.runtime.tool.Tool;
import com.jujin.agent.storage.DatedLine;
import com.jujin.agent.storage.db.PayloadStore;
import com.jujin.agent.storage.port.AnnouncementPort;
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
    void declaresThreeToolsWithWriteOnlyOnRefresh() {
        var tools = ability().toolsFor(AbilityContext.local("CN"));
        assertEquals(List.of("stock_events", "event_impact", "event_coverage", "refresh_events"),
            tools.stream().map(Tool::name).toList());
        for (var t : tools) {
            assertEquals(t.name().equals("refresh_events") ? Sensitivity.WRITE : Sensitivity.READ,
                t.sensitivity(), t.name());
            assertNotNull(t.whenToUse(), t.name());
        }
    }

    @Test
    void stockEventsMergesAnnouncementsAndNewsByDate() throws Exception {
        var r = tool("stock_events").invoke(Map.of("code", "600519", "days", 10));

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
    void emptyTimelineSuggestsCoverageCheck() throws Exception {
        var fake = new FakeSource();
        fake.announcements = List.of();
        fake.news = List.of();
        var r = new EventsAbility(fake, null).toolsFor(AbilityContext.local("CN")).stream()
            .filter(t -> t.name().equals("stock_events")).findFirst().orElseThrow()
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

    private static final class FakeSource implements EventsAbility.EventSource {
        List<AnnouncementPort.Item> announcements = List.of(
            new AnnouncementPort.Item(D2, "分红公告", "利润分配"));
        List<DatedLine> news = List.of(
            new DatedLine(D1, "茅台新闻 — 公司召开业绩说明会"));
        EventBackfillService.Options lastOptions;

        @Override public PayloadStore.Coverage coverage(String table) {
            return table.equals("announcements")
                ? new PayloadStore.Coverage(100, 10, D1.minusDays(30), D2)
                : new PayloadStore.Coverage(200, 20, D1.minusDays(30), D2);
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
