package com.jujin.agent.market.store;

import com.jujin.agent.storage.Market;
import com.jujin.agent.storage.model.DataCategory;
import com.jujin.agent.storage.model.DataItem;
import com.jujin.agent.storage.model.DataTopic;
import com.jujin.agent.market.spi.DataSpec;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * TopicCache.isFresh 的 asOfDate 分支回归测试 — 回测模式（asOfDate 非空）下
 * 缓存有数据即视为新鲜，绝不触发 live fetch（防未来数据泄漏）。
 */
class TopicCacheAsOfTest {

    /** 匿名缓存：load 恒返回一条 REALTIME 档位的数据（最严苛的新鲜度要求）。 */
    private static final TopicCache CACHE = new TopicCache() {
        @Override public java.util.Set<DataTopic> topics() { return java.util.Set.of(DataTopic.NEWS); }
        @Override public List<DataItem> load(DataSession s, DataTopic t) { return List.of(); }
    };

    private static final DataSpec REALTIME_SPEC = DataSpec.of(DataTopic.NEWS, DataSpec.Freshness.REALTIME);

    @Test
    void backtestMode_withCacheData_isAlwaysFresh() {
        // 回测模式：1 小时前的数据 + REALTIME 档位，若非 asOf 守卫必为 stale → live fetch
        var session = new DataSession("600519", Market.CN, LocalDate.of(2026, 8, 1));
        assertTrue(CACHE.isFresh(session, REALTIME_SPEC,
            List.of(new DataItem(DataCategory.NEWS, "news", "test", 7,
                Instant.now().minusSeconds(3600), "600519", "x"))),
            "回测模式缓存有数据应视为新鲜（不触发 live fetch）");
    }

    @Test
    void liveMode_staleData_triggersRefresh() {
        // 实时模式：1 小时前 + REALTIME 档位 → 不新鲜（应触发 live fetch）
        var session = new DataSession("600519", Market.CN, null);
        assertFalse(CACHE.isFresh(session, REALTIME_SPEC,
            List.of(new DataItem(DataCategory.NEWS, "news", "test", 7,
                Instant.now().minusSeconds(3600), "600519", "x"))),
            "实时模式陈旧数据应判不新鲜");
    }

    @Test
    void emptyLocal_neverFresh() {
        var session = new DataSession("600519", Market.CN, LocalDate.of(2026, 8, 1));
        assertFalse(CACHE.isFresh(session, REALTIME_SPEC, List.of()),
            "无缓存数据永远不新鲜（走 live fetch 或回退）");
    }
}
