package com.jujin.agent.local.market.adapter;

import com.jujin.agent.config.DataUtils;
import com.jujin.agent.market.client.HkKLineClient;
import com.jujin.agent.storage.Market;
import com.jujin.agent.storage.model.DataCategory;
import com.jujin.agent.storage.model.DataItem;
import com.jujin.agent.storage.model.DataTopic;
import com.jujin.agent.market.spi.SourceAdapter;
import com.jujin.agent.market.spi.SourceDescriptor;
import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Instant;
import java.util.List;
import java.util.Set;

/** Fetches HK K-line from Yahoo Finance v8 chart API. 本版 HK 写库暂停（读取保留）。 */
public final class YahooKLineAdapter implements SourceAdapter {

    private static final Logger LOG = LoggerFactory.getLogger(YahooKLineAdapter.class);

    private final HkKLineClient client;

    @Inject
    public YahooKLineAdapter(HkKLineClient client) {
        this.client = client;
    }

    @Override public String name() { return "yahoo-kline"; }
    @Override public Set<DataTopic> topics() { return Set.of(DataTopic.KLINE_DAILY); }
    @Override public Set<Market> markets() { return Set.of(Market.HK); }

    /** 本版 HK 写库暂停（writeBackMarkets 为空）；历史数据仍可由存储按 asOf 回放。 */
    @Override
    public SourceDescriptor descriptor() {
        return new SourceDescriptor(name(), SourceDescriptor.Mode.LIVE,
            SourceDescriptor.AsOfMode.STORAGE, SourceDescriptor.CostTier.FREE,
            java.util.Set.of(), null,
            "HK K 线读取源；本版写库暂停（读取保留）");
    }

    @Override
    public List<DataItem> fetch(DataTopic topic, String code, Market market) throws Exception {
        var bars = client.fetchHk(code, "2y");
        if (bars.isEmpty()) return List.of();
        var content = DataUtils.formatKlineBars(bars, "日K线", "Yahoo Finance", bars.size());
        return List.of(new DataItem(DataCategory.MARKET, "kline", "yahoo", 6,
            Instant.now(), code, content));
    }
}
