package com.jujin.agent.market.service;

import com.jujin.agent.storage.Market;

import com.jujin.agent.market.service.DataFeed;

import com.jujin.agent.storage.model.DataItem;
import com.jujin.agent.storage.model.DataTopic;
import com.jujin.agent.market.spi.SourceAdapter;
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

    /** 固定返回数据的适配器。 */
    private static final class FixedAdapter implements SourceAdapter {
        private final String name;
        private final int cred;
        private final List<DataItem> items;
        private final Set<DataTopic> topics;
        private boolean fail;
        int fetchCalls;

        FixedAdapter(String name, int cred, List<DataItem> items) {
            this(name, cred, items, Set.of(T));
        }

        FixedAdapter(String name, int cred, List<DataItem> items, Set<DataTopic> topics) {
            this.name = name;
            this.cred = cred;
            this.items = items;
            this.topics = topics;
        }

        @Override public String name() { return name; }
        @Override public Set<DataTopic> topics() { return topics; }
        @Override public Set<Market> markets() { return Set.of(Market.CN); }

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
        var feed = new DataFeed(List.of(low, high));

        // QUOTE 语义（mergeFirst）：按可信度取最高单条
        var collected = feed.collect(T, CODE, Market.CN, null);
        assertEquals("high-cred", collected.source());
        assertEquals(9, collected.credibility());

        // NEWS 语义（normalizeNews）：多源内容拼接，来源标记 merged
        var newsFeed = new DataFeed(List.of(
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
        var feed = new DataFeed(List.of(empty, first, second));

        var items = feed.fetch(T, CODE, Market.CN);
        assertEquals(1, items.size());
        assertTrue(items.get(0).content().contains("首个命中"));

        var viaMode = feed.fetch(T, CODE, Market.CN, null, DataFeed.Mode.FIRST_HIT);
        assertEquals(items, viaMode);
    }

    @Test
    void failingAdapter_isDisabledAfterThreshold() {
        var broken = new FixedAdapter("broken", 5, List.of());
        broken.fail = true;
        var good = new FixedAdapter("good", 5, List.of(item("good", "数据", 5)));
        var feed = new DataFeed(List.of(broken, good));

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
        var feed = new DataFeed(List.of(adapter));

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
        var feed = new DataFeed(List.of(broken, good));

        var collected = feed.collect(T, CODE, Market.CN, null);
        assertFalse(collected.content().isBlank());
        assertTrue(collected.content().contains("数据"));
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
        var feed = new DataFeed(List.of(realtime, history));

        var items = feed.fetch(T, CODE, Market.CN, LocalDate.of(2020, 1, 2),
            DataFeed.Mode.FIRST_HIT);

        assertEquals(1, items.size());
        assertTrue(items.get(0).content().contains("历史数据@2020-01-02"),
            "FIRST_HIT 必须把 asOf 传给适配器，不能返回实时数据");
    }

}
