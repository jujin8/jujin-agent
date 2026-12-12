package com.jujin.agent.market.source;

import com.jujin.agent.market.spi.SourceAdapter;
import com.jujin.agent.market.spi.SourceDescriptor;
import com.jujin.agent.storage.Market;
import com.jujin.agent.storage.model.DataCategory;
import com.jujin.agent.storage.model.DataItem;
import com.jujin.agent.storage.model.DataTopic;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class MarketMarketDataFeedTest {

    private static DataItem item(String source, int credibility, String text) {
        return new DataItem(DataCategory.NEWS, "news", source, credibility,
            Instant.now(), "600519", text);
    }

    private static SourceAdapter adapter(String name, boolean fails, DataItem... items) {
        return new SourceAdapter() {
            public String name() { return name; }
            public Set<DataTopic> topics() { return Set.of(DataTopic.NEWS); }
            public Set<Market> markets() { return Set.of(Market.CN); }
            public List<DataItem> fetch(DataTopic topic, String code, Market market) throws Exception {
                if (fails) throw new IllegalStateException(name + " down");
                return List.of(items);
            }
            public SourceDescriptor descriptor() {
                return new SourceDescriptor(name, SourceDescriptor.Mode.LIVE,
                    SourceDescriptor.AsOfMode.NONE, SourceDescriptor.CostTier.FREE,
                    Set.of(), null, null, null, null, null, "");
            }
        };
    }

    @Test
    void fetchMergesAdaptersAndCollectPicksBestCredibility() throws Exception {
        var low = adapter("low", false, item("low", 3, "低可信"));
        var high = adapter("high", false, item("high", 9, "高可信"));
        var feed = new MarketDataFeed(List.of(low, high), Duration.ofSeconds(2));
        try {
            var all = feed.fetch(DataTopic.NEWS, "600519", Market.CN);
            assertEquals(1, all.size(), "MERGE 返回一条按可信度合并的结果");
            var merged = feed.collect(DataTopic.NEWS, "600519", Market.CN);
            assertNotNull(merged);
            assertEquals(9, merged.credibility());
            assertEquals(2, feed.sources().size());
            assertNotNull(feed.adapterHealth());
            assertNotNull(feed.healthCheck());
        } finally {
            feed.close();
        }
    }

    @Test
    void healthCheckProbesUsOnlyTopicsWithUsSymbols() {
        var us = new SourceAdapter() {
            public String name() { return "us-news"; }
            public Set<DataTopic> topics() { return Set.of(DataTopic.NEWS); }
            public Set<Market> markets() { return Set.of(Market.US); }
            public List<DataItem> fetch(DataTopic topic, String code, Market market) {
                assertEquals("AAPL", code);
                assertEquals(Market.US, market);
                return List.of(new DataItem(DataCategory.NEWS, "news", "us-news", 8,
                    Instant.now(), code, "US probe result"));
            }
        };
        var feed = new MarketDataFeed(List.of(us), Duration.ofSeconds(1));
        try {
            var status = (java.util.Map<?, ?>) feed.healthCheck().get("NEWS");
            assertEquals(Boolean.TRUE, status.get("available"),
                "US-only topic must not be probed only with the CN 600519 symbol");
        } finally {
            feed.close();
        }
    }

    @Test
    void collectDeadlineDoesNotWaitForAdapterThatIgnoresInterrupts() throws Exception {
        var started = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        var blocked = new SourceAdapter() {
            public String name() { return "interrupt-ignoring"; }
            public Set<DataTopic> topics() { return Set.of(DataTopic.NEWS); }
            public Set<Market> markets() { return Set.of(Market.CN); }
            public List<DataItem> fetch(DataTopic topic, String code, Market market) {
                started.countDown();
                while (true) {
                    try {
                        release.await();
                        return List.of(item("interrupt-ignoring", 5, "released"));
                    } catch (InterruptedException ignored) {
                        // Simulate a provider/client that does not stop on interruption.
                    }
                }
            }
        };
        var feed = new MarketDataFeed(List.of(blocked), Duration.ofMillis(50));
        var done = new java.util.concurrent.CountDownLatch(1);
        try {
            Thread.ofVirtual().start(() -> {
                try {
                    feed.collect(DataTopic.NEWS, "600519", Market.CN);
                } finally {
                    done.countDown();
                }
            });
            assertTrue(started.await(1, java.util.concurrent.TimeUnit.SECONDS));
            assertTrue(done.await(500, java.util.concurrent.TimeUnit.MILLISECONDS),
                "collect must return at its deadline instead of waiting in ExecutorService.close()");
        } finally {
            release.countDown();
            feed.close();
        }
    }
            feed.close();
        }
    }

    @Test
    void failingAdapterIsDisabledAfterThreeFailuresAndRecovers() throws Exception {
        var bad = adapter("bad", true);
        var feed = new MarketDataFeed(List.of(bad), Duration.ofSeconds(1));
        try {
            assertTrue(feed.fetch(DataTopic.NEWS, "600519", Market.CN).isEmpty());
            feed.recordFailure(bad, "boom", 1);
            feed.recordFailure(bad, "boom", 1);
            feed.recordFailure(bad, "boom", 1);
            var source = feed.sources().getFirst();
            assertFalse(source.routingEnabled(), "连续 3 次失败应停用");
            assertTrue(source.lastError().contains("boom"));
            feed.recoverAdapters();
            assertTrue(feed.sources().getFirst().routingEnabled(), "恢复探测应重新启用");
        } finally {
            feed.close();
        }
    }

    @Test
    void skipAdaptersAndAsOfAreRespected() throws Exception {
        var a = adapter("a", false, item("a", 5, "A"));
        var feed = new MarketDataFeed(List.of(a), Duration.ofSeconds(1));
        try {
            assertTrue(feed.fetch(DataTopic.NEWS, "600519", Market.CN, Set.of("a")).isEmpty());
            var asOf = feed.fetch(DataTopic.NEWS, "600519", Market.CN,
                java.time.LocalDate.of(2025, 1, 1), MarketDataFeed.Mode.MERGE);
            assertEquals(1, asOf.size());
            assertTrue(asOf.getFirst().content().isBlank(),
                "默认 adapter 不支持 asOf，必须返回空内容而不是实时数据");
        } finally {
            feed.close();
        }
    }
}
