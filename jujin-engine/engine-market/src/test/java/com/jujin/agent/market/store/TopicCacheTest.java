package com.jujin.agent.market.store;

import com.jujin.agent.market.spi.DataSpec;
import com.jujin.agent.storage.Market;
import com.jujin.agent.storage.model.DataCategory;
import com.jujin.agent.storage.model.DataItem;
import com.jujin.agent.storage.model.DataTopic;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class TopicCacheTest {

    private static final TopicCache CACHE = new TopicCache() {
        public Set<DataTopic> topics() { return Set.of(DataTopic.NEWS); }
        public List<DataItem> load(DataSession session, DataTopic topic) { return List.of(); }
    };

    private static DataItem item(Instant at) {
        return new DataItem(DataCategory.NEWS, "news", "test", 5, at, "600519", "x");
    }

    @Test
    void emptyOrHistoricalOrTooSmallCacheIsNotFresh() {
        var live = new DataSession("600519", Market.CN, null);
        var spec = DataSpec.of(DataTopic.NEWS, DataSpec.Freshness.NEWS_CYCLE, 2);
        assertFalse(CACHE.isFresh(live, spec, List.of()));
        assertFalse(CACHE.isFresh(live, spec, List.of(item(Instant.now()))));

        var historical = new DataSession("600519", Market.CN, LocalDate.of(2025, 1, 1));
        assertTrue(CACHE.isFresh(historical, spec, List.of(item(Instant.EPOCH))));
    }

    @Test
    void freshnessUsesNewestItemAndAgeLimits() {
        var session = new DataSession("600519", Market.CN, null);
        var spec = DataSpec.of(DataTopic.NEWS, DataSpec.Freshness.NEWS_CYCLE);
        assertTrue(CACHE.isFresh(session, spec, List.of(item(Instant.now()))));
        assertFalse(CACHE.isFresh(session, spec,
            List.of(item(Instant.now().minus(Duration.ofDays(8))))));
        assertEquals(Duration.ofDays(7), TopicCache.AGE_LIMITS.get(DataSpec.Freshness.NEWS_CYCLE));
    }
}
