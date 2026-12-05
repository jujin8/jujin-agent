package com.jujin.agent.market.store;

import com.jujin.agent.storage.Market;
import com.jujin.agent.storage.model.DataCategory;
import com.jujin.agent.storage.model.DataItem;
import com.jujin.agent.storage.model.DataTopic;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class DataSessionTest {

    private static DataItem item(DataTopic topic) {
        return new DataItem(DataCategory.MARKET, topic.name(), "test", 5,
            Instant.now(), "600519", "content");
    }

    @Test
    void extendInheritsResolvedTopics() {
        var session = new DataSession("600519", Market.CN, LocalDate.of(2026, 12, 5));
        session.recordResolved(DataTopic.QUOTE, List.of(item(DataTopic.QUOTE)));
        var child = session.extend();

        assertEquals("600519", child.code());
        assertEquals(Market.CN, child.market());
        assertEquals(LocalDate.of(2026, 12, 5), child.asOfDate());
        assertEquals(1, child.resolvedCount());
        assertSame(session.getResolvedAt(DataTopic.QUOTE), child.getResolvedAt(DataTopic.QUOTE));
        assertTrue(child.summary().contains("1 topics resolved"));
    }
}
