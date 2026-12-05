package com.jujin.agent.market.client;

import com.jujin.agent.storage.model.DataCategory;
import com.jujin.agent.storage.model.DataItem;
import com.jujin.agent.storage.model.DataTopic;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class TopicNormalizerTest {

    private static DataItem item(DataTopic topic, int credibility, String content) {
        return new DataItem(DataCategory.NEWS, topic.name(), "test", credibility,
            Instant.now(), "600519", content);
    }

    @Test
    void newsMergesAndDedupesByContentPrefix() {
        var merged = TopicNormalizer.normalize(DataTopic.NEWS, List.of(
            item(DataTopic.NEWS, 5, "财联社\n同一标题\n第二条"),
            item(DataTopic.NEWS, 9, "同一标题\n第三条")));
        assertTrue(merged.content().contains("同一标题"));
        assertTrue(merged.content().contains("第二条"));
        assertTrue(merged.content().contains("第三条"));
        assertEquals(9, merged.credibility());
        assertFalse(merged.content().contains("财联社"));
    }

    @Test
    void klinePrefersHigherCredibilityPerDateAndSorts() {
        var merged = TopicNormalizer.normalize(DataTopic.KLINE_DAILY, List.of(
            item(DataTopic.KLINE_DAILY, 3, "2026-12-02 low\n2026-12-01 low"),
            item(DataTopic.KLINE_DAILY, 9, "2026-12-02 high\n2026-12-01 high")));
        assertTrue(merged.content().contains("2026-12-01 high"));
        assertTrue(merged.content().contains("2026-12-02 high"));
        assertFalse(merged.content().contains("low"));
        assertEquals(9, merged.credibility());
    }

    @Test
    void emptyItemsReturnEmptyTopic() {
        var empty = TopicNormalizer.normalize(DataTopic.NEWS, List.of());
        assertEquals(0, empty.credibility());
        assertTrue(empty.content().isBlank());
    }
}
