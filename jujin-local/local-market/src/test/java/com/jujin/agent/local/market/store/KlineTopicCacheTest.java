package com.jujin.agent.local.market.store;

import com.jujin.agent.storage.MarketTime;

import com.jujin.agent.storage.Market;
import com.jujin.agent.config.TradingCalendar;
import com.jujin.agent.local.storage.db.AdjFactorStore;
import com.jujin.agent.local.storage.db.KlineStore;
import com.jujin.agent.storage.model.DataItem;
import com.jujin.agent.storage.model.DataTopic;
import com.jujin.agent.market.spi.DataSpec;
import com.jujin.agent.market.store.DataSession;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.math.BigDecimal;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class KlineTopicCacheTest {

    @TempDir
    Path tempDir;

    private KlineTopicCache cache;
    private KlineStore store;
    private static final String CODE = "600519";

    @BeforeEach
    void setUp() {
        store = new KlineStore(tempDir);
        cache = new KlineTopicCache(store);
    }

    private static KlineStore.Bar bar(String date) {
        return new KlineStore.Bar(LocalDate.parse(date),
            BigDecimal.TEN, BigDecimal.TEN, BigDecimal.TEN, BigDecimal.TEN, 1000L, BigDecimal.ZERO);
    }

    @Test
    void topics_coversAllKlinePeriods() {
        assertEquals(
            java.util.Set.of(DataTopic.KLINE_DAILY, DataTopic.KLINE_WEEKLY, DataTopic.KLINE_MONTHLY),
            cache.topics());
    }

    @Test
    void load_returnsBarsAsFormattedItem() {
        // 以最近交易日为锚点（周末运行时 now()/now()-1 都是非交易日，会被 ref 截掉导致 flake）
        var ref = TradingCalendar.adjustToLastTradingDay(MarketTime.today(), Market.CN);
        store.upsert(List.of(bar(ref.minusDays(1).toString()),
            bar(ref.toString())), CODE, Market.CN);
        var session = new DataSession(CODE, Market.CN, null);
        var items = cache.load(session, DataTopic.KLINE_DAILY);
        assertEquals(1, items.size());
        assertTrue(items.get(0).content().contains(ref.toString()));
        assertTrue(items.get(0).content().contains("C:10"));
    }

    @Test
    void load_emptyWhenNoData() {
        var session = new DataSession(CODE, Market.CN, null);
        assertTrue(cache.load(session, DataTopic.KLINE_DAILY).isEmpty());
    }

    @Test
    void isFresh_realtimeMode_comparesLatestBarDate() {
        // store 内最后 bar 距今 >3 天 → 视为陈旧，触发 live fetch
        store.upsert(List.of(bar(MarketTime.today().minusDays(10).toString())), CODE, Market.CN);
        var session = new DataSession(CODE, Market.CN, null);
        var items = cache.load(session, DataTopic.KLINE_DAILY);
        assertFalse(cache.isFresh(session,
            DataSpec.of(DataTopic.KLINE_DAILY, DataSpec.Freshness.DAILY), items));

        // 覆盖到最近 → 新鲜
        //
        // **必须用最近交易日**：`KlineStore.sanitize` 会丢掉周末/假日行，
        // 所以周六跑这个用例时写 `MarketTime.today()` 根本落不了盘 ——
        // 曾经因此周末必红的"日期相关"假失败。
        var lastTrading = com.jujin.agent.config.TradingCalendar
            .adjustToLastTradingDay(MarketTime.today(), Market.CN);
        store.upsert(List.of(bar(lastTrading.toString())), CODE, Market.CN);
        items = cache.load(session, DataTopic.KLINE_DAILY);
        assertTrue(cache.isFresh(session,
            DataSpec.of(DataTopic.KLINE_DAILY, DataSpec.Freshness.DAILY), items));
    }

    @Test
    void isFresh_backtestMode_requiresCoverageOnly() {
        // 回测 asOfDate=2024-06-03，store 数据覆盖到 2024-06-03 即新鲜（不管多旧，绝不 live fetch）
        store.upsert(List.of(bar("2024-06-03")), CODE, Market.CN);
        var session = new DataSession(CODE, Market.CN, LocalDate.of(2024, 6, 3));
        var items = cache.load(session, DataTopic.KLINE_DAILY);
        assertTrue(cache.isFresh(session,
            DataSpec.of(DataTopic.KLINE_DAILY, DataSpec.Freshness.STABLE), items));

        // store 最新只到 2024-01-02，回测 2024-06-03 → 未覆盖，不新鲜（独立股票避免 upsert 合并干扰）
        String staleCode = "000002";
        store.upsert(List.of(bar("2024-01-02")), staleCode, Market.CN);
        var session2 = new DataSession(staleCode, Market.CN, LocalDate.of(2024, 6, 3));
        var items2 = cache.load(session2, DataTopic.KLINE_DAILY);
        assertFalse(cache.isFresh(session2,
            DataSpec.of(DataTopic.KLINE_DAILY, DataSpec.Freshness.STABLE), items2));
    }

    @Test
    void isFresh_emptyStore_neverFresh() {
        var session = new DataSession(CODE, Market.CN, null);
        assertFalse(cache.isFresh(session,
            DataSpec.of(DataTopic.KLINE_DAILY, DataSpec.Freshness.DAILY), List.<DataItem>of()));
    }
}
