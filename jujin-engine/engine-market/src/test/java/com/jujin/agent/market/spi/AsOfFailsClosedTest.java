package com.jujin.agent.market.spi;

import com.jujin.agent.storage.Market;
import com.jujin.agent.storage.model.DataItem;
import com.jujin.agent.storage.model.DataTopic;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * asOf（历史重放）默认必须 **fail-closed**。
 *
 * <p>缺陷形态：适配器的 4 参 `fetch` 默认实现"忽略日期、返回今天的数据"。
 * 于是任何走 `MarketDataFeed.collect(topic, code, market, asOfDate)` 的回放路径都会把
 * **未来数据**当历史用 —— 回测指标虚高，而且从结果上完全看不出来。
 *
 * <p>现在默认返回空：忘了覆写只会"少一份数据"（可见），不会"多一份未来数据"（不可见）。
 */
class AsOfFailsClosedTest {

    /** 只实现 3 参 fetch 的"普通"适配器（大多数上游都长这样）。 */
    private static final class TodayOnlyAdapter implements SourceAdapter {
        @Override public String name() { return "today-only"; }
        @Override public Set<DataTopic> topics() { return Set.of(DataTopic.NEWS); }
        @Override public Set<Market> markets() { return Set.of(Market.CN); }
        @Override public List<DataItem> fetch(DataTopic topic, String code, Market market) {
            return List.of(new DataItem(com.jujin.agent.storage.model.DataCategory.NEWS,
                "news", name(), 5, Instant.now(), code, "今天的一条新闻"));
        }
    }

    @Test
    void asOfRequestNeverGetsTodaysData() throws Exception {
        var adapter = new TodayOnlyAdapter();

        assertEquals(1, adapter.fetch(DataTopic.NEWS, "600519", Market.CN).size(),
            "不指定日期时照常取数");
        assertTrue(adapter.fetch(DataTopic.NEWS, "600519", Market.CN, LocalDate.of(2020, 1, 2)).isEmpty(),
            "指定历史日期时默认必须返回空，不能把今天的数据当成那天");
    }

    @Test
    void asOfNullBehavesLikeToday() throws Exception {
        var adapter = new TodayOnlyAdapter();
        assertEquals(1, adapter.fetch(DataTopic.NEWS, "600519", Market.CN, null).size());
    }
}
