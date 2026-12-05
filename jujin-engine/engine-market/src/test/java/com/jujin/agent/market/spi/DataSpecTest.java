package com.jujin.agent.market.spi;

import com.jujin.agent.storage.model.DataTopic;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class DataSpecTest {

    @Test
    void factoriesAndCacheOnlyPreserveFields() {
        var spec = DataSpec.of(DataTopic.QUOTE, DataSpec.Freshness.REALTIME, 3);
        assertEquals(3, spec.minItems());
        assertTrue(spec.allowFetch());
        var cacheOnly = spec.cacheOnly();
        assertEquals(DataTopic.QUOTE, cacheOnly.topic());
        assertEquals(DataSpec.Freshness.REALTIME, cacheOnly.freshness());
        assertEquals(3, cacheOnly.minItems());
        assertFalse(cacheOnly.allowFetch());
        assertEquals(0, DataSpec.of(DataTopic.NEWS, DataSpec.Freshness.NEWS_CYCLE).minItems());
    }
}
