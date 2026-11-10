package com.jujin.agent.market.adapter;

import com.jujin.agent.storage.DataUtils;
import com.jujin.agent.storage.Market;
import com.jujin.agent.market.client.TickFlowClient;
import com.jujin.agent.storage.db.KlineStore;
import com.jujin.agent.storage.model.DataCategory;
import com.jujin.agent.storage.model.DataItem;
import com.jujin.agent.storage.model.DataTopic;
import com.jujin.agent.market.spi.SourceAdapter;
import com.jujin.freeway.ioc.annotation.Inject;


import java.time.Instant;
import java.util.List;
import java.util.Set;
import com.jujin.agent.storage.model.KlinePeriod;

/**
 * Fetches daily/weekly/monthly K-line from TickFlow API (free tier).
 *
 * <p>Covers CN/US/HK markets via a single adapter — TickFlow provides
 * native weekly and monthly bars (no client-side aggregation needed).
 * Persists to KlineStore for downstream use.
 */
public final class TickFlowKLineAdapter implements SourceAdapter {

    private final TickFlowClient client;
    private final KlineStore klineStore;

    @Inject
    public TickFlowKLineAdapter(TickFlowClient client, KlineStore klineStore) {
        this.client = client;
        this.klineStore = klineStore;
    }

    @Override public String name() { return "tickflow-kline"; }
    @Override public Set<DataTopic> topics() { return Set.of(DataTopic.KLINE_DAILY, DataTopic.KLINE_WEEKLY, DataTopic.KLINE_MONTHLY); }
    @Override public Set<Market> markets() { return Set.of(Market.CN, Market.US, Market.HK); }

    @Override
    public List<DataItem> fetch(DataTopic topic, String code, Market market) throws Exception {
        String period = switch (topic) {
            case KLINE_WEEKLY  -> "1w";
            case KLINE_MONTHLY -> "1M";
            default             -> "1d";
        };
        int count = topic == DataTopic.KLINE_DAILY ? 800 : 800;  // 覆盖因子最大窗口 250 根（见 MootdxKLineAdapter 注释）
        var bars = client.fetch(code, market, period, count);
        if (bars.isEmpty()) return List.of();

        // Persist to local K-line store — CN 由腾讯前复权适配器(TencentFqKLineAdapter)接管，
        // TickFlow 不复权原始价(除权日跳空)会污染前复权口径，故仅 US/HK 落库。
        if (klineStore != null && market != Market.CN) {
            KlinePeriod kp = switch (topic) {
                case KLINE_WEEKLY  -> KlinePeriod.WEEKLY;
                case KLINE_MONTHLY -> KlinePeriod.MONTHLY;
                default             -> KlinePeriod.DAILY;
            };
            try { klineStore.upsert(bars, code, market, kp); }
            catch (Exception e) { /* best-effort persist */ }
        }

        String label = topic == DataTopic.KLINE_DAILY ? "日K线"
            : topic == DataTopic.KLINE_WEEKLY ? "周线" : "月线";
        String subCat = topic == DataTopic.KLINE_DAILY ? "kline"
            : topic == DataTopic.KLINE_WEEKLY ? "weekly-kline" : "monthly-kline";
        var content = DataUtils.formatKlineBars(bars, label, "TickFlow", 60);
        return List.of(new DataItem(DataCategory.MARKET, subCat, "tickflow", 7,
            Instant.now(), code, content));
    }
}
