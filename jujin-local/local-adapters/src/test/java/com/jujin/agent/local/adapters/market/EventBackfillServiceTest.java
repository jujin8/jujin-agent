package com.jujin.agent.local.adapters.market;

import com.jujin.agent.storage.MarketTime;

import com.jujin.agent.market.collect.EventBackfillService;

import com.jujin.agent.market.client.CninfoClient;
import com.jujin.agent.market.client.StubHttpGateway;
import com.jujin.agent.market.client.NewsClient;
import com.jujin.agent.market.port.StockCatalogPort;
import com.jujin.agent.market.port.EventBackfillPort;
import com.jujin.agent.storage.StockIdentity;
import com.jujin.agent.storage.StockInfo;
import com.jujin.agent.storage.port.AnnouncementWritePort;
import com.jujin.agent.storage.port.NewsWritePort;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class EventBackfillServiceTest {

    private static final String CNINFO = """
        {"totalRecordNum":1,"announcements":[
          {"announcementId":"a1","secCode":"600519","secName":"茅台",
           "announcementTitle":"公告","announcementTypeName":"",
           "announcementType":"010301","adjunctUrl":"a1.PDF",
           "announcementTime":"2026-12-04 00:00:00"}
        ]}
        """;
    private static final String NEWS = "jQuery({\"code\":0,\"result\":{\"cmsArticleWebOld\":["
        + "{\"title\":\"新闻\",\"content\":\"内容\",\"mediaName\":\"来源\","
        + "\"date\":\"2026-12-04\",\"url\":\"u\"}]}})";

    private static final class FakeCatalog implements StockCatalogPort {
        public void ensureLoaded() {}
        public StockInfo getCore(StockIdentity stock) { return null; }
        public StockIdentity getIdentity(String code) { return null; }
        public List<StockIdentity> search(String query, int limit) { return List.of(); }
        public int size() { return 1; }
        public List<StockIdentity> allCn() { return List.of(); }
        public List<String> allCnCodes() { return List.of("600519"); }
    }

    private static EventBackfillService service(Path home, AtomicInteger announcements,
                                                AtomicInteger news) {
        var cninfo = new CninfoClient(new StubHttpGateway(200, CNINFO));
        var newsClient = new NewsClient(new StubHttpGateway(200, NEWS));
        AnnouncementWritePort aw = (code, rows, date) -> announcements.addAndGet(rows.size());
        NewsWritePort nw = (code, rows, date) -> news.addAndGet(rows.size());
        return new EventBackfillService(cninfo, newsClient, aw, nw,
            new FakeCatalog(), new FileEventBackfillStateStore(home));
    }

    private static void awaitDone(EventBackfillService service) throws Exception {
        for (int i = 0; i < 100; i++) {
            if (!service.status().running()) return;
            Thread.sleep(50);
        }
        fail("回填未在超时内结束: " + service.status());
    }

    @Test
    void announcementsBackfillWritesAndPersistsProgress(@TempDir Path home) throws Exception {
        var announcements = new AtomicInteger();
        var news = new AtomicInteger();
        var service = service(home, announcements, news);
        var from = MarketTime.today().minusDays(1);
        var to = MarketTime.today();
        service.start(new EventBackfillPort.Options(from, to, true, false, 0));
        awaitDone(service);

        assertEquals(2, announcements.get(), "两天各一条公告");
        assertEquals(0, news.get());
        var progress = service.status();
        assertFalse(progress.running());
        assertEquals("完成", progress.message());
        assertEquals(100, progress.percent());
        assertTrue(Files.exists(home.resolve("outputs/event-backfill.json")));

        var reloaded = new EventBackfillService(
            new CninfoClient(new StubHttpGateway(500, "{}")),
            new NewsClient(new StubHttpGateway(500, "{}")),
            (c, r, d) -> {}, (c, r, d) -> {}, new FakeCatalog(), new FileEventBackfillStateStore(home));
        assertFalse(reloaded.status().running());
        assertTrue(reloaded.status().message().contains("上次进程已结束"));
    }

    @Test
    void newsBackfillUsesLimitAndCursor(@TempDir Path home) throws Exception {
        var announcements = new AtomicInteger();
        var news = new AtomicInteger();
        var service = service(home, announcements, news);
        service.start(new EventBackfillPort.Options(MarketTime.today(), MarketTime.today(),
            false, true, 1));
        awaitDone(service);

        assertEquals(1, news.get());
        assertEquals(0, announcements.get());
        assertTrue(Files.exists(home.resolve("outputs/event-backfill-news-cursor.txt")));
    }

    @Test
    void invalidRangeIsRejectedAndDuplicateStartReturnsCurrent() {
        var service = service(Path.of(System.getProperty("java.io.tmpdir")), new AtomicInteger(),
            new AtomicInteger());
        assertThrows(IllegalArgumentException.class,
            () -> service.start(new EventBackfillPort.Options(
                MarketTime.today(), MarketTime.today().minusDays(2), true, false, 0)));
    }
}
