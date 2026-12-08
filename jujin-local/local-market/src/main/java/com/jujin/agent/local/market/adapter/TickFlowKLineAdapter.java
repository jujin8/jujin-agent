package com.jujin.agent.local.market.adapter;

import com.jujin.agent.config.DataUtils;
import com.jujin.agent.storage.Market;
import com.jujin.agent.market.client.TickFlowClient;
import com.jujin.agent.storage.model.DataCategory;
import com.jujin.agent.storage.model.DataItem;
import com.jujin.agent.storage.model.DataTopic;
import com.jujin.agent.market.spi.SourceAdapter;
import com.jujin.agent.market.spi.SourceDescriptor;
import com.jujin.agent.local.market.normalize.MarketBarIngestor;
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
 * 本版只写 CN（不复权原始价 → 手/万元归一化后落库）；US/HK 写库暂停，读取保留。
 * 周/月线使用上游原生周期并经 ingestor 归一化；后续统一改为从 CanonicalBar 集中派生。
 */
public final class TickFlowKLineAdapter implements SourceAdapter {

    private final TickFlowClient client;
    private final MarketBarIngestor ingestor;

    @Inject
    public TickFlowKLineAdapter(TickFlowClient client, MarketBarIngestor ingestor) {
        this.client = client;
        this.ingestor = ingestor;
    }

    @Override public String name() { return "tickflow-kline"; }
    @Override public Set<DataTopic> topics() { return Set.of(DataTopic.KLINE_DAILY, DataTopic.KLINE_WEEKLY, DataTopic.KLINE_MONTHLY); }
    @Override public Set<Market> markets() { return Set.of(Market.CN, Market.US, Market.HK); }

    /** 不复权原始价；本版只写 CN（US/HK 写库停、读取保留），统一经 ingestor。 */
    @Override
    public SourceDescriptor descriptor() {
        return new SourceDescriptor(name(), SourceDescriptor.Mode.LIVE,
            SourceDescriptor.AsOfMode.STORAGE, SourceDescriptor.CostTier.FREE_TIER,
            java.util.Set.of(Market.CN),
            SourceDescriptor.PriceAdjustment.RAW,
            SourceDescriptor.VolumeUnit.LOTS,
            SourceDescriptor.AmountUnit.YUAN,
            "CNY", null,
            "分笔聚合 K 线；不复权原始价，CN 经 MarketBarIngestor 落库；US/HK 本版停写（读取保留）");
    }

    @Override
    public List<DataItem> fetch(DataTopic topic, String code, Market market) throws Exception {
        String period = switch (topic) {
            case KLINE_WEEKLY  -> "1w";
            case KLINE_MONTHLY -> "1M";
            default             -> "1d";
        };
        int count = topic == DataTopic.KLINE_DAILY ? 800 : 800;  // 覆盖因子最大窗口 250 根
        var bars = client.fetch(code, market, period, count);
        if (bars.isEmpty()) return List.of();

        // 统一写库：是否写某个市场由 descriptor().writeBackMarkets 决定（本版只有 CN）。
        if (ingestor != null && descriptor().writeBackMarkets().contains(market)) {
            KlinePeriod kp = switch (topic) {
                case KLINE_WEEKLY  -> KlinePeriod.WEEKLY;
                case KLINE_MONTHLY -> KlinePeriod.MONTHLY;
                default             -> KlinePeriod.DAILY;
            };
            try {
                ingestor.ingest(descriptor(), code, market, kp, bars, "tickflow", Instant.now(), null);
            } catch (Exception e) {
                // best-effort persist；拒绝原因进日志，不阻断本次取数
            }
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
