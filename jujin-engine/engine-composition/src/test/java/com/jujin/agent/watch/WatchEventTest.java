package com.jujin.agent.watch;

import com.jujin.agent.account.model.Alert;

import com.jujin.agent.account.service.AlertService;
import com.jujin.agent.market.client.FundFlowClient;
import com.jujin.agent.storage.Market;
import com.jujin.agent.storage.model.Announcement;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class WatchEventTest {
    private static final Instant NOW = Instant.parse("2026-11-16T02:00:00Z");

    @Test
    void priceEventIsIdempotentAndCarriesTriggerPrice() {
        var alert = new Alert("600519", "贵州茅台", new BigDecimal("1800"),
            "above", true);
        var fired = new AlertService.Fired("local", alert, new BigDecimal("1802.50"));
        var e = WatchEvent.price(fired, NOW);

        assertEquals(WatchEvent.Kind.PRICE, e.kind());
        assertEquals("price:local:600519:above:1800", e.eventId());
        assertEquals(new BigDecimal("1802.50"), e.facts().get("price"));
        assertTrue(e.summary().contains("1800"));
        // 同一预警重复扫描必须是同一个幂等键
        assertEquals(e.eventId(), WatchEvent.price(fired, NOW.plusSeconds(30)).eventId());
    }

    @Test
    void announcementsClassifyEarningsButKeepOrdinaryAnnouncements() {
        var normal = new Announcement("a1", "600519", "贵州茅台", "关于回购股份的公告",
            "其它公告", LocalDate.of(2026, 11, 16), "https://example.com/a.pdf");
        var earnings = new Announcement("a2", "600519", "贵州茅台", "2026年第三季度报告",
            "定期报告", LocalDate.of(2026, 11, 16), null);

        var n = WatchEvent.announcement("local", normal, NOW);
        var e = WatchEvent.announcement("local", earnings, NOW);

        assertEquals(WatchEvent.Kind.ANNOUNCEMENT, n.kind());
        assertEquals(WatchEvent.Kind.EARNINGS, e.kind());
        assertEquals(Market.CN, n.market());
        assertTrue(e.eventId().startsWith("announcement:local:600519:2026-11-16:"));
        assertEquals("https://example.com/a.pdf", n.facts().get("pdf"));
    }

    @Test
    void fundFlowEventIsOnePerDayPerDirection() {
        var d = new FundFlowClient.FundFlowData("600519", "贵州茅台", null,
            new BigDecimal("2.31"), "主力流入", null, null, null);
        var e = WatchEvent.fundFlow("local", d, NOW);
        var out = new FundFlowClient.FundFlowData("600519", "贵州茅台", null,
            new BigDecimal("-2.31"), "主力流出", null, null, null);
        var e2 = WatchEvent.fundFlow("local", out, NOW);

        assertEquals(WatchEvent.Kind.FUND_FLOW, e.kind());
        assertTrue(e.eventId().startsWith("fundflow:local:600519:"),
            "资金流事件按天+方向去重: " + e.eventId());
        assertNotEquals(e.eventId(), e2.eventId(), "流入/流出必须是不同幂等键");
        assertTrue(e.summary().contains("2.31"));
        assertEquals(new BigDecimal("2.31"), e.facts().get("mainFlowYi"));
    }

    @Test
    void toMapRoundTripsAndBrokenPayloadIsRejected() {
        var e = new WatchEvent("e1", WatchEvent.Kind.ANNOUNCEMENT, "local", "600519",
            "贵州茅台", Market.CN, "cninfo", NOW, "公告：测试",
            Map.of("title", "测试", "chars", 3));
        var back = WatchEvent.fromMap(e.toMap());
        assertNotNull(back, "合法 payload 必须能恢复");
        assertEquals(e.eventId(), back.eventId());
        assertEquals(e.kind(), back.kind());
        assertEquals(e.observedAt(), back.observedAt());
        assertEquals(e.facts(), back.facts());
        assertEquals(e.toMap(), back.toMap(), "恢复后再次持久化必须稳定");

        assertNull(WatchEvent.fromMap(Map.of("eventId", "x", "kind", "NOT_A_KIND",
            "accountId", "local", "code", "600519", "observedAt", NOW.toString())),
            "未知 kind 应被拒绝");
        assertNull(WatchEvent.fromMap(Map.of("eventId", "x", "kind", "PRICE",
            "accountId", "local", "code", "600519", "observedAt", "not-a-time")),
            "损坏时间应被拒绝");
        assertNull(WatchEvent.fromMap(Map.of("kind", "PRICE")), "缺字段应被拒绝");
        assertNull(WatchEvent.fromMap(null));
    }

    @Test
    void promptKeepsEventsOutOfSystemAndWrapsUntrustedJson() {
        var e = new WatchEvent("e1", WatchEvent.Kind.ANNOUNCEMENT, "local", "600519",
            "贵州茅台", Market.CN, "cninfo", NOW, "公告：测试", Map.of("title", "测试"));
        String prompt = WatchPrompt.build(java.util.List.of(e));

        assertTrue(prompt.contains("<untrusted_watch_events>"), prompt);
        assertTrue(prompt.contains("</untrusted_watch_events>"), prompt);
        assertTrue(prompt.contains("不可信事件数据"), prompt);
        assertTrue(prompt.contains("\"eventId\":\"e1\""), prompt);
        assertFalse(prompt.contains("system"), "事件不能拼进 system prompt: " + prompt);
    }
}
