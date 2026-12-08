package com.jujin.agent.local.market.adapter;

import com.jujin.agent.config.DataUtils;
import com.jujin.agent.storage.Market;
import com.jujin.agent.market.client.UsKLineClient;
import com.jujin.agent.storage.model.DataCategory;
import com.jujin.agent.storage.model.DataItem;
import com.jujin.agent.storage.model.DataTopic;
import com.jujin.agent.market.spi.SourceAdapter;
import com.jujin.agent.market.spi.SourceDescriptor;
import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/** Fetches US K-line from Sina Finance. 本版 US 写库暂停（读取与聚合仍可用）。 */
public final class SinaKLineAdapter implements SourceAdapter {

    private static final Logger LOG = LoggerFactory.getLogger(SinaKLineAdapter.class);

    private final UsKLineClient client;

    @Inject
    public SinaKLineAdapter(UsKLineClient client) {
        this.client = client;
    }

    @Override public String name() { return "sina-kline"; }
    @Override public Set<DataTopic> topics() { return Set.of(DataTopic.KLINE_DAILY, DataTopic.KLINE_WEEKLY, DataTopic.KLINE_MONTHLY); }
    @Override public Set<Market> markets() { return Set.of(Market.US); }

    /** 本版 US 写库暂停（writeBackMarkets 为空）；历史数据仍可由存储按 asOf 回放。 */
    @Override
    public SourceDescriptor descriptor() {
        return new SourceDescriptor(name(), SourceDescriptor.Mode.LIVE,
            SourceDescriptor.AsOfMode.STORAGE, SourceDescriptor.CostTier.FREE,
            java.util.Set.of(), null,
            "US K 线读取源；本版写库暂停（读取保留）");
    }

    @Override
    public List<DataItem> fetch(DataTopic topic, String code, Market market) throws Exception {
        var daily = client.fetch(code, 250); // fetch more for aggregation
        if (daily.isEmpty()) return List.of();
        return switch (topic) {
            case KLINE_DAILY -> {
                var content = DataUtils.formatKlineBars(daily, "日K线", "Sina Finance", 60);
                yield List.of(new DataItem(DataCategory.MARKET, "kline", "sina", 6,
                    Instant.now(), code, content));
            }
            case KLINE_WEEKLY, KLINE_MONTHLY -> {
                var aggregated = aggregate(daily, topic == DataTopic.KLINE_WEEKLY);
                String label = topic == DataTopic.KLINE_WEEKLY ? "周线" : "月线";
                var content = DataUtils.formatKlineBars(aggregated, label, "Sina Finance", 60);
                yield List.of(new DataItem(DataCategory.MARKET,
                    topic == DataTopic.KLINE_WEEKLY ? "weekly-kline" : "monthly-kline",
                    "sina", 6, Instant.now(), code, content));
            }
            default -> List.of();
        };
    }

    /** Aggregate daily bars into weekly or monthly. */
    private static List<UsKLineClient.UsKLine> aggregate(List<UsKLineClient.UsKLine> daily, boolean weekly) {
        if (daily.isEmpty()) return List.of();
        var result = new ArrayList<UsKLineClient.UsKLine>();
        var current = daily.get(0);
        BigDecimal open = current.open(), high = current.high(),
            low = current.low(), close = current.close();
        long volume = current.volume();
        int barWeek = isoWeekKey(current.date());
        int barMonth = current.date().getMonthValue();

        for (int i = 1; i < daily.size(); i++) {
            var b = daily.get(i);
            int w = isoWeekKey(b.date());
            int m = b.date().getMonthValue();
            boolean newBar = weekly ? (w != barWeek) : (m != barMonth);
            if (newBar) {
                result.add(new UsKLineClient.UsKLine(current.date(), open, high, low, close, volume));
                open = b.open(); high = b.high(); low = b.low(); volume = b.volume();
                barWeek = w; barMonth = m;
            } else {
                if (b.high().compareTo(high) > 0) high = b.high();
                if (b.low().compareTo(low) < 0) low = b.low();
                volume += b.volume();
            }
            close = b.close();
            current = b;
        }
        result.add(new UsKLineClient.UsKLine(current.date(), open, high, low, close, volume));
        return result;
    }

    /** ISO 周键（周一起首）：与 K 线库/TencentFqKLineAdapter 的周聚合口径一致（2026-10-19 修复对齐周错位）。 */
    private static int isoWeekKey(LocalDate d) {
        return d.get(java.time.temporal.IsoFields.WEEK_BASED_YEAR) * 100
            + d.get(java.time.temporal.IsoFields.WEEK_OF_WEEK_BASED_YEAR);
    }
}
