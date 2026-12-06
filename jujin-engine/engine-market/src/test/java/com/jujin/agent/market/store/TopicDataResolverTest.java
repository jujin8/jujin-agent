package com.jujin.agent.market.store;

import com.jujin.agent.market.source.MarketDataFeed;
import com.jujin.agent.market.spi.DataSpec;
import com.jujin.agent.market.spi.SourceAdapter;
import com.jujin.agent.storage.Market;
import com.jujin.agent.storage.model.DataCategory;
import com.jujin.agent.storage.model.DataItem;
import com.jujin.agent.storage.model.DataTopic;
import com.jujin.freeway.commons.metrics.NoopMetrics;
import com.jujin.freeway.ioc.event.EventBus;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class TopicDataResolverTest {

    private static DataItem item(String source, String content) {
        return new DataItem(DataCategory.NEWS, "news", source, 5,
            Instant.now(), "600519", content);
    }

    private static SourceAdapter adapter(DataItem item) {
        return new SourceAdapter() {
            public String name() { return "fake-news"; }
            public Set<DataTopic> topics() { return Set.of(DataTopic.NEWS); }
            public Set<Market> markets() { return Set.of(Market.CN); }
            public List<DataItem> fetch(DataTopic topic, String code, Market market) {
                return List.of(item);
            }
        };
    }

    private static final class FakeCache implements TopicCache {
        private final DataItem local;
        private final boolean fresh;

        FakeCache(DataItem local, boolean fresh) {
            this.local = local;
            this.fresh = fresh;
        }

        public Set<DataTopic> topics() { return Set.of(DataTopic.NEWS); }
        public List<DataItem> load(DataSession session, DataTopic topic) {
            return local == null ? List.of() : List.of(local);
        }
        public boolean isFresh(DataSession session, DataSpec spec, List<DataItem> data) {
            return fresh;
        }
    }

    @Test
    void freshPersistentCacheSkipsLiveFetchAndIsSessionCached() {
        var local = item("cache", "旧缓存");
        var feed = new MarketDataFeed(List.of(adapter(item("live", "实时"))));
        var bus = new EventBus(new NoopMetrics(), List.of(), null);
        try {
            var resolver = new TopicDataResolver(List.of(new FakeCache(local, true)), feed, bus);
            var session = resolver.newSession("600519", Market.CN, null);
            var spec = DataSpec.of(DataTopic.NEWS, DataSpec.Freshness.NEWS_CYCLE);
            var first = resolver.query(session, spec);
            assertEquals("旧缓存", first.getFirst().content());
            var second = resolver.query(session, spec);
            assertSame(first, second, "同会话第二次必须走 session cache");
        } finally {
            bus.close();
            feed.close();
        }
    }

    @Test
    void staleCacheFetchesLiveAndMerges() {
        var local = item("cache", "旧缓存");
        var feed = new MarketDataFeed(List.of(adapter(item("live", "实时"))));
        var bus = new EventBus(new NoopMetrics(), List.of(), null);
        try {
            var resolver = new TopicDataResolver(List.of(new FakeCache(local, false)), feed, bus);
            var session = resolver.newSession("600519", Market.CN, null);
            var spec = DataSpec.of(DataTopic.NEWS, DataSpec.Freshness.NEWS_CYCLE);
            var rows = resolver.query(session, spec);
            assertEquals(2, rows.size());
            assertTrue(rows.stream().anyMatch(r -> r.content().contains("实时")));
            assertTrue(rows.stream().anyMatch(r -> r.content().contains("旧缓存")));
        } finally {
            bus.close();
            feed.close();
        }
    }

    @Test
    void historicalSessionNeverFetchesLiveAndFallsBackToLocal() {
        var local = item("cache", "历史缓存");
        var feed = new MarketDataFeed(List.of(adapter(item("live", "实时"))));
        var bus = new EventBus(new NoopMetrics(), List.of(), null);
        try {
            var resolver = new TopicDataResolver(List.of(new FakeCache(local, false)), feed, bus);
            var session = resolver.newSession("600519", Market.CN, LocalDate.of(2025, 1, 1));
            var spec = DataSpec.of(DataTopic.NEWS, DataSpec.Freshness.REALTIME);
            var rows = resolver.query(session, spec);
            assertEquals(1, rows.size());
            assertEquals("历史缓存", rows.getFirst().content());
        } finally {
            bus.close();
            feed.close();
        }
    }

    @Test
    void searchCacheUsesStyleKeyAndAsOfInKey() {
        var bus = new EventBus(new NoopMetrics(), List.of(), null);
        try {
            var resolver = new TopicDataResolver(List.of(), null, bus);
            resolver.putSearchCache("600519", "value", "analyst", "茅台", Market.CN, null, "结果", 10);
            assertEquals("结果", resolver.querySearchCache(
                "600519", "value", "analyst", "茅台", Market.CN, null, 10));
            assertNull(resolver.querySearchCache(
                "600519", "value", "analyst", "茅台", Market.CN, LocalDate.of(2025, 1, 1), 10));
            assertNull(resolver.querySearchCache(
                "600519", "value", "analyst", "茅台", Market.CN, null, 5));
        } finally {
            bus.close();
        }
    }
}
