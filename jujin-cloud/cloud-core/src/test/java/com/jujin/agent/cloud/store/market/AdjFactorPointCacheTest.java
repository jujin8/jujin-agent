package com.jujin.agent.cloud.store.market;

import com.jujin.agent.storage.Market;
import com.jujin.agent.storage.port.FactorPoint;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class AdjFactorPointCacheTest {

    private static final LocalDate DAY = LocalDate.parse("2026-11-03");

    @Test
    void cachesPerCodeUntilInvalidated() {
        var cache = new AdjFactorPointCache();
        var loads = new AtomicInteger();
        var loader = loader(loads, 1.0);

        cache.get(1, "600519", Market.CN, loader);
        cache.get(1, "600519", Market.CN, loader);
        assertEquals(1, loads.get(), "同 ingest 同股票应命中缓存");

        cache.invalidate(1, "600519", Market.CN);
        cache.get(1, "600519", Market.CN, loader);
        assertEquals(2, loads.get(), "失效后必须重新加载");
    }

    @Test
    void keepsCodesIndependent() {
        var cache = new AdjFactorPointCache();
        var loads = new AtomicInteger();
        var loader = loader(loads, 1.0);

        cache.get(1, "600519", Market.CN, loader);
        cache.get(1, "300750", Market.CN, loader);
        assertEquals(2, loads.get());
        assertEquals(2, cache.size());
    }

    @Test
    void newIngestDropsPreviousGeneration() {
        var cache = new AdjFactorPointCache();
        var first = new AtomicInteger();
        var second = new AtomicInteger();

        cache.get(1, "600519", Market.CN, loader(first, 1.0));
        cache.get(1, "300750", Market.CN, loader(first, 1.0));
        assertEquals(2, cache.size());

        cache.get(2, "600519", Market.CN, loader(second, 2.0));
        assertEquals(1, second.get(), "换 ingest 后必须重新加载");
        assertEquals(1, cache.size(), "旧代缓存整体清空");
    }

    @Test
    void liveRevisionInvalidatesAcrossReplicas() {
        var cache = new AdjFactorPointCache();
        var loads = new AtomicInteger();
        cache.get(1, 0, "600519", Market.CN, loader(loads, 1.0));
        cache.get(1, 0, "600519", Market.CN, loader(loads, 1.0));
        assertEquals(1, loads.get(), "同 ingest + revision 应命中");

        // 另一副本原地更新 live ingest 后 bump revision：本副本缓存必须重载。
        cache.get(1, 1, "600519", Market.CN, loader(loads, 2.0));
        assertEquals(2, loads.get());
        assertEquals(2.0, cache.get(1, 1, "600519", Market.CN, loader(loads, 9.0)).get(0).factor());
        assertEquals(2, loads.get());
        assertEquals(1, cache.size(), "旧 revision 缓存整体清空");
    }

    private static java.util.function.Supplier<List<FactorPoint>> loader(
            AtomicInteger calls, double factor) {
        return () -> {
            calls.incrementAndGet();
            return List.of(new FactorPoint(DAY, factor));
        };
    }
}
