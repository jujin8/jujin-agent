package com.jujin.agent.abilities.support.dataops;

import com.jujin.agent.storage.MarketTime;

import com.jujin.agent.account.port.WatchlistPort;
import com.jujin.agent.local.market.collect.DataCollector;
import com.jujin.agent.local.market.index.StockInfoIndex;
import com.jujin.agent.market.source.MarketDataFeed;
import com.jujin.agent.market.source.MarketDataRefreshService;
import com.jujin.agent.market.source.SourceRouteProfile;
import com.jujin.agent.market.spi.SourceAdapter;
import com.jujin.agent.runtime.core.ToolStatus;
import com.jujin.agent.storage.KLineBar;
import com.jujin.agent.storage.Market;
import com.jujin.agent.local.storage.db.KlineStore;
import com.jujin.agent.storage.model.DataCategory;
import com.jujin.agent.storage.model.DataItem;
import com.jujin.agent.storage.model.DataTopic;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.function.UnaryOperator;

import static org.junit.jupiter.api.Assertions.*;

/**
 * quote 刷新回归：**本地缓存不能冒充刷新**。
 *
 * <p>tester 实测缺陷：`refresh_data(profile=local_first, codes=[600519])` 0.001s 返回 1 根 ——
 * db-kline 命中本地 60 天数据，工具却显示"写入 1 根"。refresh 路径必须排除本地缓存源，
 * 网络源没有数据时如实返回 0 根/失败。
 */
class DataRefreshServiceTest {

    private static final String CODE = "600519";

    @TempDir Path dir;

    private static final class Stub implements SourceAdapter {
        private final String name;
        private final String content;
        private final boolean fail;
        private final String failCode;
        private final Set<DataTopic> topics;
        private final Set<Market> markets;
        private final com.jujin.agent.market.spi.SourceDescriptor descriptor;
        boolean enabled = true;
        int fetchCalls;

        Stub(String name, String content, boolean fail) {
            this(name, content, fail, null);
        }

        Stub(String name, String content, boolean fail, String failCode) {
            this(name, content, fail, failCode, Set.of(DataTopic.KLINE_DAILY), Set.of(Market.CN), null);
        }

        Stub(String name, String content, boolean fail, String failCode,
             Set<DataTopic> topics, Set<Market> markets) {
            this(name, content, fail, failCode, topics, markets, null);
        }

        Stub(String name, String content, boolean fail, String failCode,
             Set<DataTopic> topics, Set<Market> markets,
             com.jujin.agent.market.spi.SourceDescriptor descriptor) {
            this.name = name;
            this.content = content;
            this.fail = fail;
            this.failCode = failCode;
            this.topics = topics;
            this.markets = markets;
            this.descriptor = descriptor;
        }

        @Override public String name() { return name; }
        @Override public Set<DataTopic> topics() { return topics; }
        @Override public Set<Market> markets() { return markets; }
        @Override public boolean isEnabled() { return enabled; }
        @Override public com.jujin.agent.market.spi.SourceDescriptor descriptor() {
            if (descriptor != null) return descriptor;
            // 默认测试源视为"写 CN KlineStore 的网络源"；特殊语义由用例显式传 descriptor。
            return new com.jujin.agent.market.spi.SourceDescriptor(name,
                com.jujin.agent.market.spi.SourceDescriptor.Mode.LIVE,
                com.jujin.agent.market.spi.SourceDescriptor.AsOfMode.NONE,
                com.jujin.agent.market.spi.SourceDescriptor.CostTier.FREE,
                Set.of(Market.CN), null, "");
        }

        @Override
        public List<DataItem> fetch(DataTopic topic, String code, Market market) {
            fetchCalls++;
            if (fail || (failCode != null && failCode.equals(code))) {
                throw new IllegalStateException("network down");
            }
            if (content == null) return List.of();
            return List.of(new DataItem(DataCategory.MARKET, "kline", name, 5,
                Instant.now(), code, content));
        }
    }

    private static final WatchlistPort NO_WATCHLIST = new WatchlistPort() {
        @Override public Set<String> load(String accountId, Market market) { return Set.of(); }
        @Override public Set<String> update(String accountId, Market market,
                                            UnaryOperator<Set<String>> mutate) { return Set.of(); }
        @Override public void save(String accountId, Market market, Set<String> stocks) {}
    };

    /** 本地缓存源（刷新必须按 mode 排除，不依赖源名特例）。 */
    private static Stub localCacheStub() {
        return new Stub("db-kline", "本地旧数据", false, null,
            Set.of(DataTopic.KLINE_DAILY), Set.of(Market.CN),
            new com.jujin.agent.market.spi.SourceDescriptor("db-kline",
                com.jujin.agent.market.spi.SourceDescriptor.Mode.LOCAL_CACHE,
                com.jujin.agent.market.spi.SourceDescriptor.AsOfMode.STORAGE,
                com.jujin.agent.market.spi.SourceDescriptor.CostTier.FREE,
                Set.of(), null, ""));
    }

    private DataRefreshService service(MarketDataFeed feed) {
        return service(feed, new KlineStore(dir));
    }

    private DataRefreshService service(MarketDataFeed feed, KlineStore store) {
        var collector = new DataCollector(feed, store,
            new com.jujin.agent.local.market.normalize.MarketBarIngestor(store), NO_WATCHLIST,
            new StockInfoIndex(dir, null), null, null);
        return new DataRefreshService(
            new MarketDataRefreshService(collector, null, null, null, null), null);
    }

    /** 写最小股票索引，供全市场采集路径读取（不触发任何网络）。 */
    private void writeStockIndex(String... codes) throws Exception {
        var marketDir = dir.resolve("market");
        Files.createDirectories(marketDir);
        var sb = new StringBuilder("{\"_meta\":{\"v\":1,\"kind\":\"stocks\"}}\n");
        for (String c : codes) {
            sb.append("{\"code\":\"").append(c)
              .append("\",\"name\":\"测试").append(c)
              .append("\",\"market\":\"CN\"}\n");
        }
        Files.writeString(marketDir.resolve("stocks.jsonl"), sb.toString());
    }

    private static KLineBar bar(LocalDate date) {
        return new KLineBar() {
            @Override public LocalDate date() { return date; }
            @Override public java.math.BigDecimal open() { return java.math.BigDecimal.ONE; }
            @Override public java.math.BigDecimal high() { return java.math.BigDecimal.ONE; }
            @Override public java.math.BigDecimal low() { return java.math.BigDecimal.ONE; }
            @Override public java.math.BigDecimal close() { return java.math.BigDecimal.ONE; }
            @Override public long volume() { return 1; }
        };
    }

    @Test
    void quoteRefreshSkipsLocalCacheAndUsesNetworkSource() {
        var local = localCacheStub();
        var live = new Stub("tencent-fq-kline", "网络新数据", false);
        var feed = new MarketDataFeed(List.of(local, live));
        try {
            var r = service(feed).refreshResult("quote", List.of(CODE), 0,
                SourceRouteProfile.LOCAL_FIRST);

            assertEquals(ToolStatus.OK, r.status(), r.text());
            assertTrue(r.text().contains("profile=local_first"), r.text());
            assertTrue(r.text().contains("1 根"), r.text());
            assertEquals(0, local.fetchCalls, "本地缓存不能参与刷新");
            assertEquals(1, live.fetchCalls, "应由网络源完成刷新");
        } finally {
            feed.close();
        }
    }

    @Test
    void quoteRefreshReportsZeroWhenOnlyLocalCacheHasData() {
        var local = localCacheStub();
        var brokenLive = new Stub("tencent-fq-kline", null, true);
        var feed = new MarketDataFeed(List.of(local, brokenLive));
        try {
            var r = service(feed).refreshResult("quote", List.of(CODE), 0,
                SourceRouteProfile.LOCAL_FIRST);

            assertEquals(ToolStatus.FAILED, r.status(), r.text());
            assertTrue(r.text().contains("0 根"), r.text());
            assertTrue(r.text().contains("0 成功 / 1 失败"), r.text());
            assertEquals(0, local.fetchCalls, "本地缓存不能兜底刷新");
        } finally {
            feed.close();
        }
    }

    @Test
    void fullMarketRefreshAllFreshIsOkNotFailure() throws Exception {
        writeStockIndex("600519", "000001");
        var store = new KlineStore(dir);
        var today = lastTradingDay();
        store.upsert(List.of(bar(today)), "600519", Market.CN);
        store.upsert(List.of(bar(today)), "000001", Market.CN);

        var local = localCacheStub();
        var live = new Stub("tencent-fq-kline", "网络新数据", false);
        var feed = new MarketDataFeed(List.of(local, live));
        try {
            // max_age_days=1 → 两只都已是最新 → 正常 no-op，必须 OK 而不是 FAILED
            var r = service(feed, store).refreshResult("quote", List.of(), freshAgeDays(),
                SourceRouteProfile.LOCAL_FIRST);

            assertEquals(ToolStatus.OK, r.status(), r.text());
            assertTrue(r.text().contains("全部已是最新"), r.text());
            assertTrue(r.text().contains("跳过 2 只"), r.text());
            assertEquals(0, local.fetchCalls, "全部新鲜时不应访问任何源（更不能碰本地缓存）");
            assertEquals(0, live.fetchCalls);
        } finally {
            feed.close();
        }
    }

    @Test
    void fullMarketRefreshPartialFailureIsPartial() throws Exception {
        writeStockIndex("600519", "000001");
        var local = localCacheStub();
        var live = new Stub("tencent-fq-kline", "网络新数据", false, "000001");
        var feed = new MarketDataFeed(List.of(local, live));
        try {
            var r = service(feed).refreshResult("quote", List.of(), 0, SourceRouteProfile.COST);

            assertEquals(ToolStatus.PARTIAL, r.status(), r.text());
            assertTrue(r.text().contains("成功 1 只"), r.text());
            assertTrue(r.text().contains("失败 1 只"), r.text());
            assertEquals(0, local.fetchCalls, "刷新排除本地缓存");
        } finally {
            feed.close();
        }
    }

    @Test
    void fullMarketRefreshZeroBarsWithoutSkipsIsFailure() throws Exception {
        writeStockIndex("600519", "000001");
        var local = localCacheStub();
        var live = new Stub("tencent-fq-kline", null, true);
        var feed = new MarketDataFeed(List.of(local, live));
        try {
            var r = service(feed).refreshResult("quote", List.of(), 0, SourceRouteProfile.SPEED);

            assertEquals(ToolStatus.FAILED, r.status(), r.text());
            assertTrue(r.text().contains("网络源无数据"), r.text());
            assertEquals(0, local.fetchCalls, "网络全失败也不能用本地缓存冒充刷新");
        } finally {
            feed.close();
        }
    }

    // ── source 强制单源 ────────────────────────────────────

    @Test
    void forcedSourceUsesOnlyThatSource() {
        var a = new Stub("tencent-fq-kline", "A 数据", false);
        var b = new Stub("sina-kline", "B 数据", false);
        var feed = new MarketDataFeed(List.of(a, b));
        try {
            var r = service(feed).refreshResult("quote", List.of(CODE), 0,
                SourceRouteProfile.COST, "tencent-fq-kline");

            assertEquals(ToolStatus.OK, r.status(), r.text());
            assertTrue(r.text().contains("source=tencent-fq-kline"), r.text());
            assertEquals(1, a.fetchCalls);
            assertEquals(0, b.fetchCalls, "强制单源不能调用其他源");
        } finally {
            feed.close();
        }
    }

    @Test
    void forcedSourceFailureDoesNotFallBack() {
        var a = new Stub("tencent-fq-kline", null, true);
        var b = new Stub("sina-kline", "B 数据", false);
        var feed = new MarketDataFeed(List.of(a, b));
        try {
            var r = service(feed).refreshResult("quote", List.of(CODE), 0,
                SourceRouteProfile.COST, "tencent-fq-kline");

            assertEquals(ToolStatus.FAILED, r.status(), r.text());
            assertTrue(r.text().contains("0 根"), r.text());
            assertTrue(r.text().contains("不回落"), r.text());
            assertEquals(0, b.fetchCalls, "失败不回落其他源");
        } finally {
            feed.close();
        }
    }

    @Test
    void unknownSourceFailsWithAvailableList() {
        var a = new Stub("tencent-fq-kline", "A", false);
        var b = new Stub("sina-kline", "B", false);
        var feed = new MarketDataFeed(List.of(a, b));
        try {
            var r = service(feed).refreshResult("quote", List.of(CODE), 0,
                SourceRouteProfile.QUALITY, "no-such-source");

            assertEquals(ToolStatus.FAILED, r.status(), r.text());
            assertTrue(r.text().contains("未知 source"), r.text());
            assertTrue(r.text().contains("tencent-fq-kline"), r.text());
            assertTrue(r.text().contains("sina-kline"), r.text());
            assertEquals(0, a.fetchCalls + b.fetchCalls);
        } finally {
            feed.close();
        }
    }

    @Test
    void localCacheSourceIsRejected() {
        var local = new Stub("db-kline", "本地旧数据", false, null,
            Set.of(DataTopic.KLINE_DAILY), Set.of(Market.CN),
            new com.jujin.agent.market.spi.SourceDescriptor("db-kline",
                com.jujin.agent.market.spi.SourceDescriptor.Mode.LOCAL_CACHE,
                com.jujin.agent.market.spi.SourceDescriptor.AsOfMode.STORAGE,
                com.jujin.agent.market.spi.SourceDescriptor.CostTier.FREE, null, ""));
        var live = new Stub("tencent-fq-kline", "网络数据", false);
        var feed = new MarketDataFeed(List.of(local, live));
        try {
            var r = service(feed).refreshResult("quote", List.of(CODE), 0,
                SourceRouteProfile.QUALITY, "db-kline");

            assertEquals(ToolStatus.FAILED, r.status(), r.text());
            assertTrue(r.text().contains("LOCAL_CACHE"), r.text());
            assertEquals(0, local.fetchCalls);
            assertEquals(0, live.fetchCalls);
        } finally {
            feed.close();
        }
    }

    @Test
    void unavailableSourceIsRejected() {
        var off = new Stub("infoway-fundamentals", "数据", false);
        off.enabled = false;
        var feed = new MarketDataFeed(List.of(off));
        try {
            var r = service(feed).refreshResult("quote", List.of(CODE), 0,
                SourceRouteProfile.QUALITY, "infoway-fundamentals");

            assertEquals(ToolStatus.FAILED, r.status(), r.text());
            assertTrue(r.text().contains("不可用"), r.text());
            assertEquals(0, off.fetchCalls);
        } finally {
            feed.close();
        }
    }

    @Test
    void circuitOpenSourceIsRejected() {
        var broken = new Stub("tencent-fq-kline", null, true);
        var feed = new MarketDataFeed(List.of(broken));
        try {
            for (int i = 0; i < 3; i++) feed.fetch(DataTopic.KLINE_DAILY, CODE, Market.CN);
            int callsBeforeRefresh = broken.fetchCalls;

            var r = service(feed).refreshResult("quote", List.of(CODE), 0,
                SourceRouteProfile.QUALITY, "tencent-fq-kline");

            assertEquals(ToolStatus.FAILED, r.status(), r.text());
            assertTrue(r.text().contains("熔断"), r.text());
            assertEquals(callsBeforeRefresh, broken.fetchCalls);
        } finally {
            feed.close();
        }
    }

    @Test
    void sourceWithoutKlineTopicIsRejected() {
        var quoteOnly = new Stub("tencent-quote", "行情", false, null,
            Set.of(DataTopic.QUOTE), Set.of(Market.CN));
        var feed = new MarketDataFeed(List.of(quoteOnly));
        try {
            var r = service(feed).refreshResult("quote", List.of(CODE), 0,
                SourceRouteProfile.QUALITY, "tencent-quote");

            assertEquals(ToolStatus.FAILED, r.status(), r.text());
            assertTrue(r.text().contains("KLINE_DAILY"), r.text());
            assertEquals(0, quoteOnly.fetchCalls);
        } finally {
            feed.close();
        }
    }

    @Test
    void sourceWithoutMarketIsRejected() {
        var usOnly = new Stub("sina-kline", "美股", false, null,
            Set.of(DataTopic.KLINE_DAILY), Set.of(Market.US));
        var feed = new MarketDataFeed(List.of(usOnly));
        try {
            var byCode = service(feed).refreshResult("quote", List.of(CODE), 0,
                SourceRouteProfile.QUALITY, "sina-kline");
            assertEquals(ToolStatus.FAILED, byCode.status(), byCode.text());
            assertTrue(byCode.text().contains("不覆盖以下代码的市场"), byCode.text());

            var allMarket = service(feed).refreshResult("quote", List.of(), 0,
                SourceRouteProfile.QUALITY, "sina-kline");
            assertEquals(ToolStatus.FAILED, allMarket.status(), allMarket.text());
            assertTrue(allMarket.text().contains("不覆盖 CN 市场"), allMarket.text());
            assertEquals(0, usOnly.fetchCalls);
        } finally {
            feed.close();
        }
    }

    @Test
    void sourceTakesPriorityOverProfileAndSaysSo() {
        var a = new Stub("tencent-fq-kline", "A", false);
        var b = new Stub("sina-kline", "B", false);
        var feed = new MarketDataFeed(List.of(a, b));
        try {
            var r = service(feed).refreshResult("quote", List.of(CODE), 0,
                SourceRouteProfile.SPEED, "sina-kline");

            assertEquals(ToolStatus.OK, r.status(), r.text());
            assertTrue(r.text().contains("source=sina-kline"), r.text());
            assertTrue(r.text().contains("profile=speed 未参与"), r.text());
            assertEquals(1, b.fetchCalls);
            assertEquals(0, a.fetchCalls);
        } finally {
            feed.close();
        }
    }

    @Test
    void sourceOnNonQuoteKindIsRejected() {
        var a = new Stub("tencent-fq-kline", "A", false);
        var feed = new MarketDataFeed(List.of(a));
        try {
            var r = service(feed).refreshResult("fundamental", List.of(CODE), 0,
                SourceRouteProfile.QUALITY, "tencent-fq-kline");

            assertEquals(ToolStatus.FAILED, r.status(), r.text());
            assertTrue(r.text().contains("只支持 kind=quote"), r.text());
            assertEquals(0, a.fetchCalls);
        } finally {
            feed.close();
        }
    }

    // ── writeBackMarkets：刷新只认真正落库的源 ─────────────

    private static com.jujin.agent.market.spi.SourceDescriptor liveDescriptor(
            String name, Set<Market> markets, Set<Market> writeBack) {
        return new com.jujin.agent.market.spi.SourceDescriptor(name,
            com.jujin.agent.market.spi.SourceDescriptor.Mode.LIVE,
            com.jujin.agent.market.spi.SourceDescriptor.AsOfMode.STORAGE,
            com.jujin.agent.market.spi.SourceDescriptor.CostTier.FREE,
            writeBack, null, "");
    }

    @Test
    void tickflowSourceIsAcceptedForCn() {
        var tickflow = new Stub("tickflow-kline", "CN 数据", false, null,
            Set.of(DataTopic.KLINE_DAILY), Set.of(Market.CN, Market.US, Market.HK),
            liveDescriptor("tickflow-kline", Set.of(Market.CN, Market.US, Market.HK),
                Set.of(Market.CN)));
        var feed = new MarketDataFeed(List.of(tickflow));
        try {
            var r = service(feed).refreshResult("quote", List.of(CODE), 0,
                SourceRouteProfile.QUALITY, "tickflow-kline");

            assertEquals(ToolStatus.OK, r.status(), r.text());
            assertEquals(1, tickflow.fetchCalls);
        } finally {
            feed.close();
        }
    }

    @Test
    void nonCnRefreshIsRejected() {
        var live = new Stub("tencent-fq-kline", "数据", false);
        var feed = new MarketDataFeed(List.of(live));
        try {
            var byCode = service(feed).refreshResult("quote", List.of("AAPL"), 0,
                SourceRouteProfile.QUALITY);
            assertEquals(ToolStatus.FAILED, byCode.status(), byCode.text());
            assertTrue(byCode.text().contains("只支持 CN"), byCode.text());

            var bySource = service(feed).refreshResult("quote", List.of("AAPL"), 0,
                SourceRouteProfile.QUALITY, "tencent-fq-kline");
            assertEquals(ToolStatus.FAILED, bySource.status(), bySource.text());
            assertTrue(bySource.text().contains("只支持 CN"), bySource.text());
            assertEquals(0, live.fetchCalls);
        } finally {
            feed.close();
        }
    }

    @Test
    void sourceWithoutCnWriteBackIsRejected() {
        var usWriter = new Stub("sina-kline", "美股", false, null,
            Set.of(DataTopic.KLINE_DAILY), Set.of(Market.CN, Market.US),
            liveDescriptor("sina-kline", Set.of(Market.CN, Market.US), Set.of(Market.US)));
        var feed = new MarketDataFeed(List.of(usWriter));
        try {
            var r = service(feed).refreshResult("quote", List.of(CODE), 0,
                SourceRouteProfile.QUALITY, "sina-kline");
            assertEquals(ToolStatus.FAILED, r.status(), r.text());
            assertTrue(r.text().contains("不写 CN 的 KlineStore"), r.text());
            assertEquals(0, usWriter.fetchCalls);
        } finally {
            feed.close();
        }
    }

    @Test
    void nonSourceRefreshOnlyCountsSourcesWritingTheMarket() throws Exception {
        writeStockIndex(CODE);
        var tencent = new Stub("tencent-fq-kline", "腾讯数据", false, null,
            Set.of(DataTopic.KLINE_DAILY), Set.of(Market.CN),
            liveDescriptor("tencent-fq-kline", Set.of(Market.CN), Set.of(Market.CN)));
        var tickflow = new Stub("tickflow-kline", "tickflow 数据", false, null,
            Set.of(DataTopic.KLINE_DAILY), Set.of(Market.CN, Market.US, Market.HK),
            liveDescriptor("tickflow-kline", Set.of(Market.CN, Market.US, Market.HK),
                Set.of(Market.US, Market.HK)));
        var feed = new MarketDataFeed(List.of(tencent, tickflow));
        try {
            var r = service(feed).refreshResult("quote", List.of(), 0, SourceRouteProfile.QUALITY);

            assertEquals(ToolStatus.OK, r.status(), r.text());
            assertEquals(1, tencent.fetchCalls);
            assertEquals(0, tickflow.fetchCalls, "不写 CN 的源不能参与 CN 刷新");
        } finally {
            feed.close();
        }
    }

    @Test
    void forcedSourceAllFreshIsStillOk() throws Exception {
        writeStockIndex(CODE);
        var store = new KlineStore(dir);
        store.upsert(List.of(bar(lastTradingDay())), CODE, Market.CN);
        var tencent = new Stub("tencent-fq-kline", "腾讯", false, null,
            Set.of(DataTopic.KLINE_DAILY), Set.of(Market.CN),
            liveDescriptor("tencent-fq-kline", Set.of(Market.CN), Set.of(Market.CN)));
        var feed = new MarketDataFeed(List.of(tencent));
        try {
            var r = service(feed, store).refreshResult("quote", List.of(), freshAgeDays(),
                SourceRouteProfile.QUALITY, "tencent-fq-kline");

            assertEquals(ToolStatus.OK, r.status(), r.text());
            assertTrue(r.text().contains("全部已是最新"), r.text());
            assertEquals(0, tencent.fetchCalls);
        } finally {
            feed.close();
        }
    }

    @Test
    void forcedSourceFullMarketPartialIsPartial() throws Exception {
        writeStockIndex("600519", "000001");
        var tencent = new Stub("tencent-fq-kline", "腾讯", false, "000001",
            Set.of(DataTopic.KLINE_DAILY), Set.of(Market.CN),
            liveDescriptor("tencent-fq-kline", Set.of(Market.CN), Set.of(Market.CN)));
        var feed = new MarketDataFeed(List.of(tencent));
        try {
            var r = service(feed).refreshResult("quote", List.of(), 0,
                SourceRouteProfile.QUALITY, "tencent-fq-kline");

            assertEquals(ToolStatus.PARTIAL, r.status(), r.text());
            assertTrue(r.text().contains("成功 1 只"), r.text());
            assertTrue(r.text().contains("失败 1 只"), r.text());
        } finally {
            feed.close();
        }
    }

    @Test
    void unknownSourceListOnlyShowsKlineWritersForTargetMarket() {
        var kline = new Stub("tencent-fq-kline", "K", false);
        var quoteOnly = new Stub("tencent-quote", "Q", false, null,
            Set.of(DataTopic.QUOTE), Set.of(Market.CN));
        var news = new Stub("eastmoney-news", "N", false, null,
            Set.of(DataTopic.NEWS), Set.of(Market.CN));
        var feed = new MarketDataFeed(List.of(kline, quoteOnly, news));
        try {
            var r = service(feed).refreshResult("quote", List.of(CODE), 0,
                SourceRouteProfile.QUALITY, "nope");

            assertEquals(ToolStatus.FAILED, r.status(), r.text());
            assertTrue(r.text().contains("tencent-fq-kline"), r.text());
            assertFalse(r.text().contains("tencent-quote"), r.text());
            assertFalse(r.text().contains("eastmoney-news"), r.text());
        } finally {
            feed.close();
        }
    }

    /**
     * "新鲜"的 maxAgeDays：截止日 = now - maxAgeDays，最新交易日必须**严格晚于**截止日。
     * 周末运行时 now 不是交易日（最新数据是周五），固定传 1 会让截止日=周五 → 被判 stale。
     * 这里按"距最新交易日的自然日天数 + 1"取值，工作日仍是 1，语义不变。
     */
    private static int freshAgeDays() {
        return (int) java.time.temporal.ChronoUnit.DAYS.between(lastTradingDay(), MarketTime.today()) + 1;
    }

    /** 最新交易日：KlineStore 会丢弃周末/假日 bar，测试不能用 MarketTime.today() 直接造数据（周末会红）。 */
    private static LocalDate lastTradingDay() {
        var d = MarketTime.today();
        while (!com.jujin.agent.config.TradingCalendar.isTradingDay(d, Market.CN)) {
            d = d.minusDays(1);
        }
        return d;
    }
}
