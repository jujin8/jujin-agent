package com.jujin.agent.local.market.service;

import com.jujin.agent.storage.Market;

import com.jujin.agent.market.source.MarketDataFeed;

import com.jujin.agent.storage.model.DataItem;
import com.jujin.agent.storage.model.DataTopic;
import com.jujin.agent.local.market.adapter.DbKLineAdapter;
import com.jujin.agent.local.market.adapter.SinaKLineAdapter;
import com.jujin.agent.local.market.adapter.TencentFqKLineAdapter;
import com.jujin.agent.local.market.adapter.TickFlowKLineAdapter;
import com.jujin.agent.local.market.adapter.YahooKLineAdapter;
import com.jujin.agent.market.spi.SourceAdapter;
import com.jujin.agent.market.spi.SourceDescriptor;
import com.jujin.agent.market.source.SourceRouteProfile;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class DataFeedTest {

    private static final DataTopic T = DataTopic.QUOTE;
    private static final String CODE = "600519";

    private static DataItem item(String source, String content, int cred) {
        return new DataItem(com.jujin.agent.storage.model.DataCategory.MARKET,
            "quote", source, cred, Instant.now(), CODE, content);
    }

    /** 固定返回数据的适配器（非 final：个别用例需要覆盖 fetch 模拟阻塞）。 */
    private static class FixedAdapter implements SourceAdapter {
        private final String name;
        private final int cred;
        private final List<DataItem> items;
        private final Set<DataTopic> topics;
        private final SourceDescriptor descriptor;
        private boolean fail;
        private boolean enabled = true;
        int fetchCalls;

        FixedAdapter(String name, int cred, List<DataItem> items) {
            this(name, cred, items, Set.of(T), null);
        }

        FixedAdapter(String name, int cred, List<DataItem> items, Set<DataTopic> topics) {
            this(name, cred, items, topics, null);
        }

        FixedAdapter(String name, int cred, List<DataItem> items, Set<DataTopic> topics,
                     SourceDescriptor descriptor) {
            this.name = name;
            this.cred = cred;
            this.items = items;
            this.topics = topics;
            this.descriptor = descriptor;
        }

        @Override public String name() { return name; }
        @Override public Set<DataTopic> topics() { return topics; }
        @Override public Set<Market> markets() { return Set.of(Market.CN); }
        @Override public SourceDescriptor descriptor() {
            return descriptor != null ? descriptor : SourceAdapter.super.descriptor();
        }
        @Override public boolean isEnabled() { return enabled; }

        @Override
        public List<DataItem> fetch(DataTopic topic, String code, Market market) {
            fetchCalls++;
            if (fail) throw new IllegalStateException(name + " down");
            return items;
        }
    }

    @Test
    void mergeMode_combinesAllAdaptersByCredibility() {
        var low = new FixedAdapter("low-cred", 3, List.of(item("low-cred", "低可信数据", 3)));
        var high = new FixedAdapter("high-cred", 9, List.of(item("high-cred", "高可信数据", 9)));
        var feed = new MarketDataFeed(List.of(low, high));

        // QUOTE 语义（mergeFirst）：按可信度取最高单条
        var collected = feed.collect(T, CODE, Market.CN, null);
        assertEquals("high-cred", collected.source());
        assertEquals(9, collected.credibility());

        // NEWS 语义（normalizeNews）：多源内容拼接，来源标记 merged
        var newsFeed = new MarketDataFeed(List.of(
            new FixedAdapter("n1", 3, List.of(item("n1", "新闻甲", 3)), Set.of(DataTopic.NEWS)),
            new FixedAdapter("n2", 9, List.of(item("n2", "新闻乙", 9)), Set.of(DataTopic.NEWS))));
        var news = newsFeed.collect(DataTopic.NEWS, CODE, Market.CN, null);
        assertEquals("merged", news.source());
        assertTrue(news.content().contains("新闻甲"));
        assertTrue(news.content().contains("新闻乙"));
        assertEquals(9, news.credibility());
    }

    @Test
    void firstHitMode_returnsFirstNonEmptyInPriorityOrder() {
        var empty = new FixedAdapter("empty", 5, List.of());
        var first = new FixedAdapter("first", 5, List.of(item("first", "首个命中", 5)));
        var second = new FixedAdapter("second", 5, List.of(item("second", "不应到达", 5)));
        var feed = new MarketDataFeed(List.of(empty, first, second));

        var items = feed.fetch(T, CODE, Market.CN);
        assertEquals(1, items.size());
        assertTrue(items.get(0).content().contains("首个命中"));

        var viaMode = feed.fetch(T, CODE, Market.CN, null, MarketDataFeed.Mode.FIRST_HIT);
        assertEquals(items, viaMode);
    }

    @Test
    void failingAdapter_isDisabledAfterThreshold() {
        var broken = new FixedAdapter("broken", 5, List.of());
        broken.fail = true;
        var good = new FixedAdapter("good", 5, List.of(item("good", "数据", 5)));
        var feed = new MarketDataFeed(List.of(broken, good));

        // 3 次失败后 broken 被禁用
        for (int i = 0; i < 3; i++) feed.fetch(T, CODE, Market.CN);
        var health = feed.adapterHealth();
        @SuppressWarnings("unchecked")
        var brokenHealth = (java.util.Map<String, Object>) health.get("broken");
        assertEquals(false, brokenHealth.get("enabled"));
        assertEquals(3, ((Number) brokenHealth.get("failures")).intValue());
        // 禁用后不再被打扰，good 仍正常服务
        var items = feed.fetch(T, CODE, Market.CN);
        assertEquals(1, items.size());
    }

    @Test
    void healthCheckCachesProbeWithinTtl() {
        var adapter = new FixedAdapter("cached", 5,
            List.of(item("cached", "缓存探测", 5)));
        var feed = new MarketDataFeed(List.of(adapter));

        var first = feed.healthCheck();
        assertEquals(1, adapter.fetchCalls,
            "健康探测应按 topic 触发一次真实 fetch");
        var second = feed.healthCheck();

        assertEquals(1, adapter.fetchCalls,
            "第二次健康检查应命中缓存，不能重复请求上游");
        assertSame(first, second, "缓存命中应返回同一份快照");
    }

    @Test
    void mergeMode_singleAdapterFailureStillProducesData() {
        var broken = new FixedAdapter("broken", 5, List.of());
        broken.fail = true;
        var good = new FixedAdapter("good", 5, List.of(item("good", "数据", 5)));
        var feed = new MarketDataFeed(List.of(broken, good));

        var collected = feed.collect(T, CODE, Market.CN, null);
        assertFalse(collected.content().isBlank());
        assertTrue(collected.content().contains("数据"));
    }

    /** 带 mode/cost 描述的固定适配器（路由排序测试用）。 */
    private static FixedAdapter described(String name, int cred, String content,
                                          SourceDescriptor.Mode mode,
                                          SourceDescriptor.CostTier cost) {
        return new FixedAdapter(name, cred, List.of(item(name, content, cred)), Set.of(T),
            new SourceDescriptor(name, mode, SourceDescriptor.AsOfMode.NONE, cost, null, ""));
    }

    /** 只有历史模式能取数的适配器：FIRST_HIT 必须把 asOf 传下去，不能偷偷回退实时源。 */
    private static final class AsOfOnlyAdapter implements SourceAdapter {
        private final String name;
        AsOfOnlyAdapter(String name) { this.name = name; }
        @Override public String name() { return name; }
        @Override public Set<DataTopic> topics() { return Set.of(T); }
        @Override public Set<Market> markets() { return Set.of(Market.CN); }
        @Override public List<DataItem> fetch(DataTopic topic, String code, Market market) {
            return List.of(item(name, "实时数据（不应命中）", 5));
        }
        @Override public List<DataItem> fetch(DataTopic topic, String code, Market market,
                                             LocalDate asOfDate) {
            return asOfDate == null ? List.of()
                : List.of(item(name, "历史数据@" + asOfDate, 5));
        }
    }

    @Test
    void firstHitMode_passesAsOfDateAndDoesNotLeakRealtime() {
        var realtime = new FixedAdapter("realtime", 9, List.of(item("realtime", "今天", 9)));
        var history = new AsOfOnlyAdapter("history");
        var feed = new MarketDataFeed(List.of(realtime, history));

        var items = feed.fetch(T, CODE, Market.CN, LocalDate.of(2020, 1, 2),
            MarketDataFeed.Mode.FIRST_HIT);

        assertEquals(1, items.size());
        assertTrue(items.get(0).content().contains("历史数据@2020-01-02"),
            "FIRST_HIT 必须把 asOf 传给适配器，不能返回实时数据");
    }

    // ═══════════════════════════════════════════════════════════
    // 运行时数据源台账
    // ═══════════════════════════════════════════════════════════

    @Test
    void sources_preserveRegistrationOrderAndStaticMetadata() {
        var plain = new FixedAdapter("plain", 5, List.of());
        var cache = new FixedAdapter("db-kline", 5, List.of(), Set.of(T),
            new SourceDescriptor("db-kline", SourceDescriptor.Mode.LOCAL_CACHE, SourceDescriptor.AsOfMode.STORAGE, null, "本地库"));
        var authed = new FixedAdapter("infoway", 5, List.of(), Set.of(T),
            new SourceDescriptor("infoway-fundamentals", SourceDescriptor.Mode.LIVE, SourceDescriptor.AsOfMode.NONE,
                "INFOWAY_API_KEY", "需要 key"));
        var feed = new MarketDataFeed(List.of(plain, cache, authed));
        try {
            var sources = feed.sources();
            assertEquals(List.of("plain", "db-kline", "infoway"),
                sources.stream().map(MarketDataFeed.SourceInfo::id).toList());
            assertEquals(List.of(0, 1, 2),
                sources.stream().map(MarketDataFeed.SourceInfo::registrationOrder).toList());

            var first = sources.get(0);
            assertEquals("plain", first.provider(), "provider 默认用 adapter name");
            assertEquals(SourceDescriptor.Mode.LIVE, first.mode());
            assertEquals(SourceDescriptor.AsOfMode.NONE, first.asOf());
            assertNull(first.authEnv());
            assertEquals(0, first.successCount());
            assertEquals(0, first.failureCount());
            assertEquals(0, first.consecutiveFailures());
            assertNull(first.lastSuccess());
            assertNull(first.lastFailure());
            assertNull(first.lastError());
            assertNull(first.lastLatencyMs());
            assertTrue(first.available());
            assertFalse(first.circuitOpen());
            assertTrue(first.routingEnabled());
            assertTrue(first.topics().contains(T));
            assertTrue(first.markets().contains(Market.CN));
            assertTrue(first.writeBackMarkets().isEmpty(), "默认描述不声明写库市场");

            assertEquals(SourceDescriptor.Mode.LOCAL_CACHE, sources.get(1).mode());
            assertEquals(SourceDescriptor.AsOfMode.STORAGE, sources.get(1).asOf());
            assertEquals("INFOWAY_API_KEY", sources.get(2).authEnv());
        } finally {
            feed.close();
        }
    }

    @Test
    void sources_trackSuccessfulFetchStats() {
        var good = new FixedAdapter("good", 5, List.of(item("good", "数据", 5)));
        var feed = new MarketDataFeed(List.of(good));
        try {
            feed.collect(T, CODE, Market.CN, null);

            var info = feed.sources().get(0);
            assertEquals(1, info.successCount());
            assertEquals(0, info.failureCount());
            assertEquals(0, info.consecutiveFailures());
            assertNotNull(info.lastSuccess());
            assertNotNull(info.lastLatencyMs());
            assertTrue(info.lastLatencyMs() >= 0, "成功调用要记录耗时");
            assertTrue(info.available());
            assertFalse(info.circuitOpen());
            assertTrue(info.routingEnabled());
        } finally {
            feed.close();
        }
    }

    @Test
    void sources_trackFailuresUntilAdapterDisabled() {
        var broken = new FixedAdapter("broken", 5, List.of());
        broken.fail = true;
        var feed = new MarketDataFeed(List.of(broken));
        try {
            for (int i = 0; i < 3; i++) feed.fetch(T, CODE, Market.CN);

            var info = feed.sources().get(0);
            assertFalse(info.routingEnabled(), "连续失败 3 次应停止路由");
            assertTrue(info.circuitOpen(), "熔断应打开");
            assertTrue(info.available(), "凭证仍可用，只是被熔断");
            assertEquals(3, info.consecutiveFailures());
            assertEquals(3, info.failureCount());
            assertEquals(0, info.successCount());
            assertNotNull(info.lastFailure());
            assertEquals("broken down", info.lastError());
            assertNotNull(info.lastLatencyMs(), "失败调用也要记录耗时");

            // /api/datafeed 现有 DTO 映射依赖的旧字段必须保持原样
            @SuppressWarnings("unchecked")
            var health = (java.util.Map<String, Object>) feed.adapterHealth().get("broken");
            assertEquals(false, health.get("enabled"));
            assertEquals(3, ((Number) health.get("failures")).intValue());
            assertNotNull(health.get("lastFailure"));
            assertEquals(3, ((Number) health.get("failureCount")).intValue());
            assertEquals(3, ((Number) health.get("consecutiveFailures")).intValue());
            assertEquals("broken down", health.get("lastError"));
        } finally {
            feed.close();
        }
    }

    @Test
    void unavailableAdapter_isNeverRoutedAndReportedUnavailable() {
        var off = new FixedAdapter("off", 5, List.of(item("off", "不应被调用", 5)));
        off.enabled = false;
        var on = new FixedAdapter("on", 5, List.of(item("on", "数据", 5)));
        var feed = new MarketDataFeed(List.of(off, on));
        try {
            var firstHit = feed.fetch(T, CODE, Market.CN);
            assertEquals(1, firstHit.size(), "应只由可用源供数");
            assertTrue(firstHit.get(0).content().contains("数据"));
            feed.collect(T, CODE, Market.CN, null);

            assertEquals(0, off.fetchCalls, "isEnabled()=false 的源不能进入路由");
            assertTrue(on.fetchCalls >= 1);

            var offInfo = feed.sources().get(0);
            assertFalse(offInfo.available(), "凭证/配置不可用");
            assertFalse(offInfo.circuitOpen(), "不是熔断");
            assertFalse(offInfo.routingEnabled(), "实际不会被尝试");
            assertEquals(0, offInfo.successCount());
            assertEquals(0, offInfo.failureCount());

            var onInfo = feed.sources().get(1);
            assertTrue(onInfo.available());
            assertTrue(onInfo.routingEnabled());
            assertFalse(onInfo.circuitOpen());
        } finally {
            feed.close();
        }
    }

    @Test
    void mergeMode_emptyResultRecordsLatencyButNotSuccess() {
        var quiet = new FixedAdapter("quiet", 5, List.of());
        var feed = new MarketDataFeed(List.of(quiet));
        try {
            // 先制造两次真实失败（未到 3 次熔断阈值）
            quiet.fail = true;
            for (int i = 0; i < 2; i++) feed.fetch(T, CODE, Market.CN);
            quiet.fail = false;

            feed.collect(T, CODE, Market.CN, null);

            var info = feed.sources().get(0);
            assertEquals(0, info.successCount(), "MERGE 空结果不能算成功");
            assertEquals(2, info.failureCount());
            assertEquals(2, info.consecutiveFailures(), "空结果不能把连续失败清零");
            assertNull(info.lastSuccess(), "空结果不能更新最近成功时间");
            assertNotNull(info.lastLatencyMs(), "空结果也要记录耗时");
            assertFalse(info.circuitOpen());
        } finally {
            feed.close();
        }
    }

    @Test
    void mergeMode_timeoutRecordsFailure() {
        var slow = new FixedAdapter("slow", 5, List.of(item("slow", "太慢", 5))) {
            @Override
            public List<DataItem> fetch(DataTopic topic, String code, Market market) {
                try {
                    Thread.sleep(1_000);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("interrupted by deadline");
                }
                return super.fetch(topic, code, market);
            }
        };
        var feed = new MarketDataFeed(List.of(slow), java.time.Duration.ofMillis(150));
        try {
            feed.collect(T, CODE, Market.CN, null);

            var info = feed.sources().get(0);
            assertEquals(1, info.failureCount(), "超时应当记一次失败");
            assertEquals(0, info.successCount());
            assertTrue(info.lastError() != null && info.lastError().contains("timeout"), info.lastError());
            assertNotNull(info.lastLatencyMs(), "超时也要记录耗时");
        } finally {
            feed.close();
        }
    }

    @Test
    void klineAdaptersDeclareWriteBackMarkets() {
        var tencent = new TencentFqKLineAdapter(null, null, null, null, null, null).descriptor();
        assertEquals(Set.of(Market.CN), tencent.writeBackMarkets(), "腾讯写 CN");
        assertEquals(SourceDescriptor.PriceAdjustment.RAW, tencent.priceAdjustment());
        assertEquals(SourceDescriptor.VolumeUnit.LOTS, tencent.volumeUnit());
        assertEquals(SourceDescriptor.AmountUnit.YUAN, tencent.amountUnit());
        assertEquals("CNY", tencent.currency());

        assertTrue(new SinaKLineAdapter(null).descriptor().writeBackMarkets().isEmpty(),
            "本版 US 写库暂停（读取保留）");
        assertTrue(new YahooKLineAdapter(null).descriptor().writeBackMarkets().isEmpty(),
            "本版 HK 写库暂停（读取保留）");

        var tickflow = new TickFlowKLineAdapter(null, null).descriptor();
        assertEquals(Set.of(Market.CN), tickflow.writeBackMarkets(), "本版 TickFlow 只写 CN");
        assertEquals(SourceDescriptor.PriceAdjustment.RAW, tickflow.priceAdjustment());
        assertEquals(SourceDescriptor.VolumeUnit.LOTS, tickflow.volumeUnit());
        assertEquals(SourceDescriptor.AmountUnit.YUAN, tickflow.amountUnit());

        assertTrue(new DbKLineAdapter(null).descriptor().writeBackMarkets().isEmpty(),
            "本地缓存不声明写库市场（刷新本来也拒绝）");
    }

    @Test
    void klinePersistenceAdaptersDeclareStorageAsOf() {
        assertEquals(SourceDescriptor.AsOfMode.STORAGE,
            new SinaKLineAdapter(null).descriptor().asOf(), "sina-kline 历史读取来自存储");
        assertEquals(SourceDescriptor.AsOfMode.STORAGE,
            new YahooKLineAdapter(null).descriptor().asOf(), "yahoo-kline 历史读取来自存储");
        assertEquals(SourceDescriptor.AsOfMode.STORAGE,
            new TickFlowKLineAdapter(null, null).descriptor().asOf(), "tickflow-kline 写 KlineStore");
    }

    @Test
    void healthCheckDoesNotPolluteLedgerStatsOrAvailability() {
        var good = new FixedAdapter("probe", 5, List.of(item("probe", "数据", 5)));
        var off = new FixedAdapter("off", 5, List.of(item("off", "不应被调用", 5)));
        off.enabled = false;
        var feed = new MarketDataFeed(List.of(good, off));
        try {
            feed.healthCheck();

            var goodInfo = feed.sources().get(0);
            assertEquals(0, goodInfo.successCount(), "健康探测不能改写成功次数");
            assertEquals(0, goodInfo.failureCount());
            assertNull(goodInfo.lastSuccess(), "健康探测不能改写最近成功");
            assertNull(goodInfo.lastLatencyMs(), "健康探测不能改写最近延迟");
            assertFalse(goodInfo.circuitOpen());

            assertEquals(0, off.fetchCalls, "不可用源不参与探测");
            var offInfo = feed.sources().get(1);
            assertFalse(offInfo.available());
            assertFalse(offInfo.routingEnabled());
            assertFalse(offInfo.circuitOpen());
        } finally {
            feed.close();
        }
    }

    @Test
    void sources_surviveBrokenAdapterMetadata() {
        var broken = new BrokenMetaAdapter();
        var good = new FixedAdapter("good", 5, List.of(item("good", "数据", 5)));
        var feed = new MarketDataFeed(List.of(broken, good));
        try {
            var sources = feed.sources();
            assertEquals(2, sources.size(), "坏掉一个源不能让整个台账失败");

            var b = sources.get(0);
            assertEquals("broken-meta", b.id());
            assertFalse(b.available());
            assertFalse(b.circuitOpen());
            assertFalse(b.routingEnabled());
            assertTrue(b.notes().contains("台账读取失败"), b.notes());
            assertFalse(b.notes().length() > 100, "异常原因要截断: " + b.notes());

            assertEquals("good", sources.get(1).id());
            assertTrue(sources.get(1).routingEnabled());
        } finally {
            feed.close();
        }
    }

    /** name() 正常但 topics()/descriptor() 坏掉的适配器。 */
    private static final class BrokenMetaAdapter implements SourceAdapter {
        @Override public String name() { return "broken-meta"; }
        @Override public Set<DataTopic> topics() { throw new IllegalStateException("meta down"); }
        @Override public Set<Market> markets() { return Set.of(Market.CN); }
        @Override public List<DataItem> fetch(DataTopic topic, String code, Market market) {
            return List.of();
        }
    }

    @Test
    void sources_doNotTriggerAnyAdapterFetch() {
        var adapter = new FixedAdapter("quiet", 5, List.of(item("quiet", "数据", 5)));
        var feed = new MarketDataFeed(List.of(adapter));
        try {
            var sources = feed.sources();
            var health = feed.adapterHealth();

            assertEquals(1, sources.size());
            assertNotNull(health.get("quiet"));
            assertEquals(0, adapter.fetchCalls, "台账与健康快照都不能触发 fetch");
        } finally {
            feed.close();
        }
    }

    // ═══════════════════════════════════════════════════════════
    // SourceRouteProfile 路由策略
    // ═══════════════════════════════════════════════════════════

    @Test
    void qualityProfileMergesAllSourcesByCredibility() {
        var low = new FixedAdapter("low", 3, List.of(item("low", "低可信", 3)));
        var high = new FixedAdapter("high", 9, List.of(item("high", "高可信", 9)));
        var feed = new MarketDataFeed(List.of(low, high));
        try {
            var item = feed.collect(T, CODE, Market.CN, null, SourceRouteProfile.QUALITY);
            assertEquals("high", item.source());
            assertEquals(9, item.credibility());
        } finally {
            feed.close();
        }
    }

    @Test
    void speedProfilePrefersFastestKnownLatency() {
        var slow = new FixedAdapter("slow", 9, List.of(item("slow", "慢源", 9))) {
            @Override
            public List<DataItem> fetch(DataTopic topic, String code, Market market) {
                try {
                    Thread.sleep(30);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return super.fetch(topic, code, market);
            }
        };
        var fast = new FixedAdapter("fast", 5, List.of(item("fast", "快源", 5)));
        var off = new FixedAdapter("off", 9, List.of(item("off", "不可用", 9)));
        off.enabled = false;
        var feed = new MarketDataFeed(List.of(slow, fast, off));
        try {
            feed.collect(T, CODE, Market.CN, null);   // MERGE 一次，记录两者实测延迟
            var items = feed.fetch(T, CODE, Market.CN, null, SourceRouteProfile.SPEED);

            assertEquals(1, items.size());
            assertTrue(items.get(0).content().contains("快源"), "SPEED 应选实测延迟更低者");
            assertEquals(0, off.fetchCalls, "不可用源不参与任何 profile");

            int calls = fast.fetchCalls;
            feed.sources();
            feed.sources();
            assertEquals(calls, fast.fetchCalls, "sources() 只读，不能因 profile 改变触发 fetch");
        } finally {
            feed.close();
        }
    }

    @Test
    void costProfilePrefersFreeSources() {
        var paid = described("paid", 9, "付费源", SourceDescriptor.Mode.LIVE,
            SourceDescriptor.CostTier.PAID);
        var tier = described("tier", 7, "免费额度源", SourceDescriptor.Mode.LIVE,
            SourceDescriptor.CostTier.FREE_TIER);
        var free = described("free", 5, "免费源", SourceDescriptor.Mode.LIVE,
            SourceDescriptor.CostTier.FREE);
        var feed = new MarketDataFeed(List.of(paid, tier, free));
        try {
            var item = feed.collect(T, CODE, Market.CN, null, SourceRouteProfile.COST);
            assertTrue(item.content().contains("免费源"), "COST 应优先 FREE");
        } finally {
            feed.close();
        }
    }

    @Test
    void localFirstProfilePrefersLocalCacheOverCheaperLive() {
        var liveFree = described("live-free", 9, "实时免费源", SourceDescriptor.Mode.LIVE,
            SourceDescriptor.CostTier.FREE);
        var localPaid = described("local-paid", 5, "本地付费缓存", SourceDescriptor.Mode.LOCAL_CACHE,
            SourceDescriptor.CostTier.PAID);
        var derived = described("derived", 5, "派生源", SourceDescriptor.Mode.DERIVED,
            SourceDescriptor.CostTier.FREE);
        var feed = new MarketDataFeed(List.of(liveFree, derived, localPaid));
        try {
            var item = feed.collect(T, CODE, Market.CN, null, SourceRouteProfile.LOCAL_FIRST);
            assertTrue(item.content().contains("本地付费缓存"),
                "LOCAL_FIRST 先看 mode（本地缓存/派生）再看成本");
        } finally {
            feed.close();
        }
    }

    @Test
    void profileRoutingSkipsCircuitOpenAdapters() {
        var broken = new FixedAdapter("broken", 9, List.of(item("broken", "坏源", 9)));
        broken.fail = true;
        var good = new FixedAdapter("good", 5, List.of(item("good", "好源", 5)));
        var feed = new MarketDataFeed(List.of(broken, good));
        try {
            for (int i = 0; i < 3; i++) feed.fetch(T, CODE, Market.CN);   // 熔断
            int callsAtOpen = broken.fetchCalls;

            var items = feed.fetch(T, CODE, Market.CN, null, SourceRouteProfile.SPEED);
            assertEquals(1, items.size());
            assertTrue(items.get(0).content().contains("好源"));
            assertEquals(callsAtOpen, broken.fetchCalls, "熔断源不参与任何 profile");
        } finally {
            feed.close();
        }
    }

    @Test
    void localFirstWithSkipUsesLiveSourceButWithoutSkipUsesLocalCache() {
        var local = new FixedAdapter("db-kline", 8, List.of(item("db-kline", "本地旧数据", 8)),
            Set.of(T), new SourceDescriptor("db-kline", SourceDescriptor.Mode.LOCAL_CACHE,
                SourceDescriptor.AsOfMode.STORAGE, SourceDescriptor.CostTier.FREE, null, ""));
        var live = new FixedAdapter("tencent-fq-kline", 9, List.of(item("tencent-fq-kline", "网络新数据", 9)),
            Set.of(T), new SourceDescriptor("tencent-fq-kline", SourceDescriptor.Mode.LIVE,
                SourceDescriptor.AsOfMode.STORAGE, SourceDescriptor.CostTier.FREE, null, ""));
        var feed = new MarketDataFeed(List.of(local, live));
        try {
            // 普通采集：本地缓存仍参与，并因 LOCAL_FIRST 排在最前
            var normal = feed.collect(T, CODE, Market.CN, null, SourceRouteProfile.LOCAL_FIRST);
            assertTrue(normal.content().contains("本地旧数据"));

            // 刷新：排除本地缓存后，profile 只在网络源之间排序
            var refreshed = feed.collect(T, CODE, Market.CN, null, Set.of("db-kline"),
                SourceRouteProfile.LOCAL_FIRST);
            assertTrue(refreshed.content().contains("网络新数据"), refreshed.content());

            var speed = feed.fetch(T, CODE, Market.CN, null, Set.of("db-kline"),
                SourceRouteProfile.SPEED);
            assertEquals(1, speed.size());
            assertTrue(speed.get(0).content().contains("网络新数据"));
        } finally {
            feed.close();
        }
    }

    @Test
    void qualityWithSkipDoesNotFallBackToLocalCache() {
        var local = new FixedAdapter("db-kline", 8, List.of(item("db-kline", "本地旧数据", 8)),
            Set.of(T), new SourceDescriptor("db-kline", SourceDescriptor.Mode.LOCAL_CACHE,
                SourceDescriptor.AsOfMode.STORAGE, SourceDescriptor.CostTier.FREE, null, ""));
        var brokenLive = new FixedAdapter("tencent-fq-kline", 9, List.of());
        brokenLive.fail = true;
        var feed = new MarketDataFeed(List.of(local, brokenLive));
        try {
            // 不排除时 MERGE 仍能拿到本地缓存（普通采集路径）
            var normal = feed.collect(T, CODE, Market.CN, null, SourceRouteProfile.QUALITY);
            assertTrue(normal.content().contains("本地旧数据"));

            // 刷新排除本地缓存：网络全失败 → 空结果，不能用旧数据冒充刷新
            var refreshed = feed.collect(T, CODE, Market.CN, null, Set.of("db-kline"),
                SourceRouteProfile.QUALITY);
            assertTrue(refreshed.content().isBlank(), refreshed.content());
        } finally {
            feed.close();
        }
    }

    @Test
    void onlyAdaptersRoutesOnlySelectedSource() {
        var a = new FixedAdapter("tencent-fq-kline", 9, List.of(item("tencent-fq-kline", "A 数据", 9)));
        var b = new FixedAdapter("sina-kline", 5, List.of(item("sina-kline", "B 数据", 5)));
        var feed = new MarketDataFeed(List.of(a, b));
        try {
            var item = feed.collect(T, CODE, Market.CN, null, Set.of(),
                Set.of("sina-kline"), SourceRouteProfile.QUALITY);
            assertTrue(item.content().contains("B 数据"), item.content());
            assertEquals(0, a.fetchCalls, "onlyAdapters 之外的源不能被调用");
            assertEquals(1, b.fetchCalls);

            var items = feed.fetch(T, CODE, Market.CN, null, Set.of(),
                Set.of("tencent-fq-kline"), SourceRouteProfile.COST);
            assertEquals(1, items.size());
            assertTrue(items.get(0).content().contains("A 数据"));
            assertEquals(1, a.fetchCalls);
            assertEquals(1, b.fetchCalls);
        } finally {
            feed.close();
        }
    }

    @Test
    void skipAndOnlyAdaptersIntersect() {
        var a = new FixedAdapter("a-source", 5, List.of(item("a-source", "A", 5)));
        var b = new FixedAdapter("b-source", 5, List.of(item("b-source", "B", 5)));
        var feed = new MarketDataFeed(List.of(a, b));
        try {
            // only={a,b} 且 skip={a} → 只剩 b
            var item = feed.collect(T, CODE, Market.CN, null, Set.of("a-source"),
                Set.of("a-source", "b-source"), SourceRouteProfile.QUALITY);
            assertTrue(item.content().contains("B"), item.content());
            assertEquals(0, a.fetchCalls);
            assertEquals(1, b.fetchCalls);

            // only 与 skip 指向同一个源 → 交集为空，不回落
            var empty = feed.collect(T, CODE, Market.CN, null, Set.of("a-source"),
                Set.of("a-source"), SourceRouteProfile.COST);
            assertTrue(empty.content().isBlank(), empty.content());
        } finally {
            feed.close();
        }
    }

    @Test
    void emptyOnlyAdaptersKeepsNormalRouting() {
        var a = new FixedAdapter("a-source", 3, List.of(item("a-source", "A", 3)));
        var b = new FixedAdapter("b-source", 9, List.of(item("b-source", "B", 9)));
        var feed = new MarketDataFeed(List.of(a, b));
        try {
            var merged = feed.collect(T, CODE, Market.CN, null, Set.of(), Set.of(),
                SourceRouteProfile.QUALITY);
            assertEquals("b-source", merged.source(), "空 onlyAdapters = 不限制，行为与原来一致");
            assertEquals(1, a.fetchCalls);
            assertEquals(1, b.fetchCalls);
        } finally {
            feed.close();
        }
    }

    @Test
    void profileRoutingSurvivesDescriptorFailure() {
        var brokenDesc = new FixedAdapter("broken-desc", 9, List.of(item("broken-desc", "坏描述源", 9))) {
            @Override public SourceDescriptor descriptor() {
                throw new IllegalStateException("descriptor down");
            }
        };
        var ok = new FixedAdapter("ok", 5, List.of(item("ok", "正常源", 5)));
        var feed = new MarketDataFeed(List.of(brokenDesc, ok));
        try {
            var item = feed.collect(T, CODE, Market.CN, null, SourceRouteProfile.SPEED);
            assertNotNull(item);
            assertFalse(item.content().isBlank(), "descriptor 异常应按 LIVE/FREE 兜底排序，不能中断路由");
        } finally {
            feed.close();
        }
    }

}
