package com.jujin.agent.cloud;

import com.jujin.agent.cloud.store.market.CloudDatasets;

import com.jujin.agent.cloud.adapter.cache.CloudAnnouncementTopicCache;
import com.jujin.agent.cloud.adapter.cache.CloudFundFlowTopicCache;
import com.jujin.agent.cloud.adapter.cache.CloudFundamentalsTopicCache;
import com.jujin.agent.cloud.adapter.cache.CloudIndustryTopicCache;
import com.jujin.agent.cloud.adapter.cache.CloudKlineTopicCache;
import com.jujin.agent.cloud.adapter.cache.CloudMarginTopicCache;
import com.jujin.agent.cloud.adapter.cache.CloudNewsTopicCache;
import com.jujin.agent.cloud.adapter.market.CloudLatestQuote;
import com.jujin.agent.cloud.adapter.market.CloudMarketDataGateway;
import com.jujin.agent.cloud.adapter.market.CloudQuoteFetch;
import com.jujin.agent.cloud.adapter.market.CloudStockCatalog;
import com.jujin.agent.cloud.adapter.market.CloudStockClassification;


import com.jujin.agent.cloud.store.market.AdjFactorPointCache;
import com.jujin.agent.cloud.store.market.CloudDataVersionStore;
import com.jujin.agent.cloud.store.CloudDatabase;
import com.jujin.agent.cloud.store.market.PostgresAnnouncementStore;
import com.jujin.agent.cloud.store.market.PostgresFundFlowStore;
import com.jujin.agent.cloud.store.market.PostgresFundamentalStore;
import com.jujin.agent.cloud.store.market.PostgresKlineStore;
import com.jujin.agent.cloud.store.market.PostgresKlineWriter;
import com.jujin.agent.cloud.store.market.PostgresMarginStore;
import com.jujin.agent.cloud.store.market.PostgresNewsStore;
import com.jujin.agent.cloud.store.market.PostgresValuationStore;
import com.jujin.agent.market.source.MarketDataFeed;
import com.jujin.agent.market.spi.DataSpec;
import com.jujin.agent.market.store.TopicCache;
import com.jujin.agent.market.store.TopicDataResolver;
import com.jujin.agent.storage.Market;
import com.jujin.agent.storage.model.DataTopic;
import com.jujin.agent.storage.model.KlinePeriod;
import com.jujin.freeway.commons.coercion.CoercerDefault;
import com.jujin.freeway.commons.metrics.NoopMetrics;
import com.jujin.freeway.ioc.event.EventBus;
import com.jujin.freeway.ioc.symbol.SymbolProvider;
import com.jujin.freeway.ioc.symbol.SymbolSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class CloudMarketReadTest {

    private static final String CODE = "600519";
    // 报价/日成交量/缓存读取按 A 股最近交易日回溯：锚定最近交易日，避免固定样本跨日或遇周末
    // 被查询窗口排除。
    private static final LocalDate D4 = com.jujin.agent.config.TradingCalendar
        .adjustToLastTradingDay(com.jujin.agent.storage.MarketTime.today(Market.CN), Market.CN);
    private static final LocalDate D3 = D4.minusDays(1);
    private static final LocalDate D2 = D4.minusDays(2);

    private CloudDatabase db;
    private CloudDataVersionStore versions;
    private CloudStockCatalog catalog;
    private CloudStockClassification classification;
    private PostgresKlineStore klines;
    private CloudLatestQuote latest;
    private CloudQuoteFetch quotes;
    private CloudMarketDataGateway gateway;
    private TopicDataResolver resolver;

    @BeforeEach
    void setUp() {
        PostgresTestSupport.configure();
        db = new CloudDatabase(SymbolSource.of(new CoercerDefault(),
            SymbolProvider.systemProperties()));
        versions = new CloudDataVersionStore(db);
        catalog = new CloudStockCatalog(db, versions);
        classification = new CloudStockClassification(db);
        klines = new PostgresKlineStore(db, versions, new AdjFactorPointCache());
        var fundamentals = new PostgresFundamentalStore(db, versions);
        var news = new PostgresNewsStore(db, versions);
        var announcements = new PostgresAnnouncementStore(db, versions);
        var margins = new PostgresMarginStore(db, versions);
        var fundFlows = new PostgresFundFlowStore(db, versions);
        var valuations = new PostgresValuationStore(db, versions);
        latest = new CloudLatestQuote(klines, catalog, valuations);
        quotes = new CloudQuoteFetch(latest, klines, catalog);
        List<TopicCache> caches = List.of(
            new CloudKlineTopicCache(klines),
            new CloudFundamentalsTopicCache(fundamentals),
            new CloudNewsTopicCache(news),
            new CloudAnnouncementTopicCache(announcements),
            new CloudMarginTopicCache(margins),
            new CloudFundFlowTopicCache(fundFlows),
            new CloudIndustryTopicCache(classification, valuations));
        resolver = new TopicDataResolver(caches, new MarketDataFeed(List.of()),
            new EventBus(new NoopMetrics(), List.of(), null));
        gateway = new CloudMarketDataGateway(catalog, klines, latest, resolver);
    }

    @AfterEach
    void tearDown() {
        if (db != null) db.close();
        PostgresTestSupport.clear();
    }

    @Test
    void gatewayAndTopicCachesReadActivePostgres() {
        seed();

        var identity = gateway.resolveIdentity(CODE, Market.CN);
        assertEquals("贵州茅台", identity.name());
        var info = gateway.getStockInfo(identity);
        assertNotNull(info);
        assertEquals("白酒", info.industry());
        assertEquals(List.of("白酒", "消费"), info.conceptTags());
        assertTrue(gateway.getStockInfoStable(identity).industry().isEmpty(),
            "历史/回测模式不能注入今天的行业快照");

        assertEquals(3, gateway.getKLine(identity).size());
        var quote = gateway.getQuote(identity);
        assertNotNull(quote);
        assertEquals(0, new BigDecimal("12").compareTo(quote.curPrice()));
        assertEquals(0, new BigDecimal("11").compareTo(quote.lastClose()));
        assertEquals(9.0909, quote.changePct().doubleValue(), 1e-4);
        assertEquals("贵州茅台", quote.name());
        assertEquals(25.5, quote.peTtm().doubleValue(), 1e-9);
        assertEquals(8.1, quote.pb().doubleValue(), 1e-9);
        assertEquals(2100.0, quote.totalValue().doubleValue(), 1e-9);
        assertEquals("cloud-eod", quote.source());

        var session = resolver.newSession(CODE, Market.CN, null);
        assertTopic(session, DataTopic.KLINE_DAILY, "C:12");
        assertTopic(session, DataTopic.FINANCIALS, "reportDate");
        assertTopic(session, DataTopic.NEWS, "股价创新高");
        assertTopic(session, DataTopic.POLICY, "股东大会");
        assertTopic(session, DataTopic.MARGIN, "融资余额");
        assertTopic(session, DataTopic.FUND_FLOW, "主力净流入");
        assertTopic(session, DataTopic.INDUSTRY, "白酒");

        assertNotNull(gateway.getData(DataTopic.NEWS, identity));
    }

    @Test
    void valuationSnapshotAndMarketCapsReadPg() {
        seed();
        var store = new PostgresValuationStore(db, versions);
        var snapshot = store.snapshot(D4).orElseThrow();
        assertEquals(D4, snapshot.date());
        assertEquals(25.5, snapshot.byCode().get(CODE).peTtm().doubleValue(), 1e-9);

        var caps = store.marketCaps(D4).orElseThrow();
        assertEquals(210_000_000_000.0, caps.byCode().get(CODE), 1e-9);

        // 请求日无数据 → 回退到之前最近一份，并带出实际日期
        assertEquals(D4, store.snapshot(D4.plusDays(10)).orElseThrow().date());
    }

    @Test
    void quoteFetchServesIndexesAndDailyVolumes() {
        db.db().execute("INSERT INTO cloud_stock(code,name,market,exchange,board,area,industry,"
                + "concepts) VALUES (?, ?, 'CN', 'SSE', 'MAIN', '贵州', '白酒', '[]')",
            CODE, "贵州茅台");
        var writer = new PostgresKlineWriter(db, versions);
        writer.upsert(List.of(bar(D2, "10"), bar(D3, "11"), bar(D4, "12")),
            CODE, Market.CN, KlinePeriod.DAILY);
        writer.upsertIndex(List.of(bar(D3, "4000"), bar(D4, "4100")),
            "000300", Market.CN, KlinePeriod.DAILY);

        var batch = quotes.fetch(List.of(CODE), Market.CN);
        assertNotNull(batch.get(CODE));
        assertEquals(12.0, batch.get(CODE).curPrice().doubleValue(), 1e-9);

        var indexes = quotes.fetchBySymbols(List.of("sh000300"));
        var index = indexes.get("000300");
        assertNotNull(index);
        assertEquals(4100.0, index.curPrice().doubleValue(), 1e-9);
        assertEquals(2.5, index.changePct().doubleValue(), 1e-9);
        assertNull(index.amount(), "指数 bars 的 amt 不可当成交额");

        var volumes = quotes.fetchDailyVolumes(CODE, Market.CN, 3);
        assertEquals(3, volumes.size());
        assertEquals(D4.toString(), volumes.getLast()[0]);
        assertEquals("100", volumes.getLast()[1]);
    }

    @Test
    void catalogIgnoresIndexOnlyCodes() {
        long ingest = versions.begin(CloudDatasets.BARS, "test:index", null);
        db.db().execute("INSERT INTO cloud_bars(code,market,period,is_index,d,o,h,l,c,v,amt,"
                + "ingest_id) VALUES (?, 'CN', 'D', 1, ?, 10, 11, 9, 10, 100, 1000, ?)",
            "000300", D4, ingest);
        db.db().execute("INSERT INTO cloud_bars(code,market,period,is_index,d,o,h,l,c,v,amt,"
                + "ingest_id) VALUES (?, 'CN', 'D', 0, ?, 10, 11, 9, 10, 100, 1000, ?)",
            CODE, D4, ingest);
        versions.loaded(ingest, 2, D4.toString(), D4.toString());
        versions.promote(CloudDatasets.BARS, ingest, "v1");

        var catalog = new CloudStockCatalog(db, versions);
        assertEquals(1, catalog.size());
        assertNull(catalog.getIdentity("000300"));
        assertNotNull(catalog.getIdentity(CODE));
    }

    private void assertTopic(com.jujin.agent.market.store.DataSession session,
                             DataTopic topic, String expected) {
        var items = resolver.query(session, DataSpec.of(topic, DataSpec.Freshness.DAILY));
        assertFalse(items.isEmpty(), topic + " 应有持久缓存内容");
        assertTrue(items.getLast().content().contains(expected),
            topic + " 内容缺少: " + expected + " => " + items.getLast().content());
    }

    private void seed() {
        db.db().execute("INSERT INTO cloud_stock(code,name,market,exchange,board,area,industry,"
                + "concepts) VALUES (?, ?, 'CN', 'SSE', 'MAIN', '贵州', '白酒', ?)",
            CODE, "贵州茅台", "[\"白酒\",\"消费\"]");
        new PostgresKlineWriter(db, versions).upsert(List.of(
            bar(D2, "10"), bar(D3, "11"), bar(D4, "12")),
            CODE, Market.CN, KlinePeriod.DAILY);

        long fin = versions.begin("reference.fin_data", "test:fin", null);
        db.db().execute("INSERT INTO cloud_fin_data(code,report_date,announce_date,revenue,"
                + "net_profit,ingest_id) VALUES (?, ?, ?, ?, ?, ?)",
            CODE, LocalDate.of(2026, 9, 30), LocalDate.of(2026, 10, 20),
            1000.0, 500.0, fin);
        versions.promote("reference.fin_data", fin, "fin-v1");

        payload(CloudDatasets.NEWS, "cloud_news",
            "{\"date\":\"2026-12-04\",\"title\":\"股价创新高\",\"text\":\"白酒板块走强\"}");
        payload(CloudDatasets.ANNOUNCEMENTS, "cloud_announcements",
            "{\"date\":\"2026-12-03\",\"title\":\"股东大会决议\",\"type\":\"股东大会\",\"pdf\":\"\"}");
        payload(CloudDatasets.MARGIN, "cloud_margin",
            "{\"date\":\"2026-12-04\",\"text\":\"融资余额 47.7 亿元，净买入 -0.47 亿元\"}");
        payload(CloudDatasets.FUNDFLOW, "cloud_fundflow",
            "{\"date\":\"2026-12-04\",\"content\":\"主力净流入 1.2 亿元\"}");
        payload(CloudDatasets.VALUATION, "cloud_valuation",
            "{\"date\":\"2026-12-04\",\"peTtm\":25.5,\"pbMrq\":8.1,\"psTtm\":10.2,"
                + "\"pcfOcfTtm\":20.0,\"totalMcap\":210000000000}");
    }

    private void payload(String dataset, String table, String json) {
        long ingest = versions.begin(dataset, "test:" + table, null);
        if (table.equals("cloud_news") || table.equals("cloud_announcements")) {
            db.db().execute("INSERT INTO " + table + "(code,as_of,id,payload,ingest_id) "
                    + "VALUES (?, ?, ?, ?, ?)",
                CODE, D4, table + "-1", json, ingest);
        } else {
            db.db().execute("INSERT INTO " + table + "(code,as_of,payload,ingest_id) "
                    + "VALUES (?, ?, ?, ?)",
                CODE, D4, json, ingest);
        }
        versions.promote(dataset, ingest, dataset + "-v1");
    }

    private static com.jujin.agent.storage.KLineBar bar(LocalDate date, String close) {
        return CloudTestBars.bar(date, close);
    }
}
