package com.jujin.agent.market.client;

import com.jujin.agent.storage.Market;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;

import static org.junit.jupiter.api.Assertions.*;

class NewsClientTest {

    private static final String JSONP = "jQuery({\"code\":0,\"result\":{\"cmsArticleWebOld\":["
        + "{\"title\":\"<em>茅台</em>发布公告\",\"content\":\"内容\",\"mediaName\":\"证券时报\","
        + "\"date\":\"2026-12-05 10:00:00\",\"url\":\"https://example.com/a\"},"
        + "{\"title\":\"第二条\",\"content\":\"x\",\"date\":\"2026/12/04\",\"url\":\"u2\"}"
        + "]}})";

    @Test
    void fetchPageParsesJsonpAndStripsHtml() throws Exception {
        var client = new NewsClient(new StubHttpGateway(200, JSONP));
        var rows = client.fetchPage("600519", Market.CN, 1, 10);
        assertEquals(2, rows.size());
        assertEquals("茅台发布公告", rows.getFirst().title());
        assertEquals("证券时报", rows.getFirst().source());
        assertEquals(LocalDate.of(2026, 12, 5), rows.getFirst().date());
        assertEquals("2026-12-04", rows.getLast().date().toString());
    }

    @Test
    void nonJsonpOrBadPayloadReturnsEmpty() throws Exception {
        assertTrue(new NewsClient(new StubHttpGateway(200, "not-json"))
            .fetchPage("600519", Market.CN, 1, 10).isEmpty());
        assertTrue(new NewsClient(new StubHttpGateway(200, "jQuery({\"code\":1})"))
            .fetchPage("600519", Market.CN, 1, 10).isEmpty());
    }

    @Test
    void formatGubaAndArticlesSmoke() {
        assertEquals("暂无股吧热帖。", NewsClient.formatGuba(java.util.List.of()));
    }
}
