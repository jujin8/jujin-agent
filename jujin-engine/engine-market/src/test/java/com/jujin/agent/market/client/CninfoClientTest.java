package com.jujin.agent.market.client;

import org.junit.jupiter.api.Test;

import java.time.LocalDate;

import static org.junit.jupiter.api.Assertions.*;

class CninfoClientTest {

    private static final String BODY = """
        {"totalRecordNum":2,"announcements":[
          {"announcementId":"a1","secCode":"600519","secName":"贵州茅台",
           "announcementTitle":"<em>2025年年度报告</em>","announcementTypeName":"",
           "announcementType":"01010503||010301","adjunctUrl":"finalpage/2026-03-01/a1.PDF",
           "announcementTime":1767225600000},
          {"announcementId":"a2","secCode":"600519","secName":"贵州茅台",
           "announcementTitle":"风险提示公告","announcementTypeName":"风险提示",
           "announcementType":"010112","announcementTime":"2026-12-04 00:00:00"}
        ]}
        """;

    @Test
    void fetchParsesOfficialTypeHtmlAndPdfUrl() throws Exception {
        var client = new CninfoClient(new StubHttpGateway(200, BODY));
        var rows = client.fetch("600519", 10);
        assertEquals(2, rows.size());
        assertEquals("2025年年度报告", rows.getFirst().title());
        assertEquals("年报", rows.getFirst().typeName());
        assertTrue(rows.getFirst().pdfUrl().endsWith("a1.PDF"));
        assertEquals(LocalDate.of(2026, 1, 1), rows.getFirst().date());
        assertEquals("2026-12-04", rows.getLast().date().toString());
    }

    @Test
    void datePageReadsTotalAndHttpErrorsReturnEmpty() throws Exception {
        var page = new CninfoClient(new StubHttpGateway(200, BODY))
            .fetchByDatePage(LocalDate.of(2026, 12, 5), 1, 30);
        assertEquals(2, page.total());
        assertEquals(2, page.items().size());

        assertTrue(new CninfoClient(new StubHttpGateway(500, "{}"))
            .fetch("600519", 10).isEmpty());
        var empty = new CninfoClient(new StubHttpGateway(500, "{}"))
            .fetchByDatePage(LocalDate.of(2026, 12, 5), 1, 30);
        assertTrue(empty.items().isEmpty());
        assertEquals(0, empty.total());
    }

    @Test
    void formatAndHtmlStripAreStable() {
        assertEquals("标题", CninfoClient.stripHtml("<em>标题</em>"));
        assertEquals("暂无近期上市公司公告。", CninfoClient.format(null));
    }
}
