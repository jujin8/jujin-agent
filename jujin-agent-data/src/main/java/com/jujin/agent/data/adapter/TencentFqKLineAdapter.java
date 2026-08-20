package com.jujin.agent.data.adapter;

import com.jujin.agent.data.DataUtils;
import com.jujin.agent.data.Market;
import com.jujin.agent.data.KLineBar;
import com.jujin.agent.data.TencentFqKLineClient;
import com.jujin.agent.data.db.KlineStore;
import com.jujin.agent.data.model.DataCategory;
import com.jujin.agent.data.model.DataItem;
import com.jujin.agent.data.model.DataTopic;
import com.jujin.agent.data.spi.SourceAdapter;
import com.jujin.freeway.ioc.annotation.Inject;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoField;
import java.time.temporal.IsoFields;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * 腾讯前复权 K 线适配器（A 股 CN）— {@code ifzq.gtimg.cn/appstock/app/fqkline}。
 *
 * <p><b>CN 市场 K 线唯一持久化来源</b>：腾讯 qfq 返回前复权连续价（无除权缺口），
 * 与回测引擎（无送转股数调整）口径匹配。TickFlow/Mootdx 返回不复权原始价，
 * 其 CN 写入已停用（见 DataModule 注册顺序），防止除权日跳空被误判为亏损。
 *
 * <p>周/月 K 由前复权日 K 聚合（Sina 同款逻辑，ALIGNED_WEEK 口径）。
 */
public final class TencentFqKLineAdapter implements SourceAdapter {

    private final TencentFqKLineClient client;
    private final KlineStore klineStore;
    private static final LocalDate HIST_START = LocalDate.of(2015, 1, 1);

    @Inject
    public TencentFqKLineAdapter(TencentFqKLineClient client, KlineStore klineStore) {
        this.client = client;
        this.klineStore = klineStore;
    }

    @Override public String name() { return "tencent-fq-kline"; }
    @Override public Set<DataTopic> topics() { return Set.of(DataTopic.KLINE_DAILY, DataTopic.KLINE_WEEKLY, DataTopic.KLINE_MONTHLY); }
    @Override public Set<Market> markets() { return Set.of(Market.CN); }

    @Override
    public List<DataItem> fetch(DataTopic topic, String code, Market market) throws Exception {
        return fetch(topic, code, market, null);
    }

    @Override
    public List<DataItem> fetch(DataTopic topic, String code, Market market, LocalDate asOfDate) throws Exception {
        // 回测/历史模式：禁止 live fetch（防未来数据泄漏），历史由 LocalDataStore 按 asOf 读取。
        if (asOfDate != null) return List.of();
        var daily = client.fetch(code, market, HIST_START, LocalDate.now());
        if (daily.isEmpty()) return List.of();

        if (klineStore != null) {
            try { klineStore.upsert(daily, code, market, KlineStore.Period.DAILY); }
            catch (Exception e) { /* best-effort persist */ }
        }

        return switch (topic) {
            case KLINE_DAILY -> List.of(new DataItem(DataCategory.MARKET, "kline",
                "tencent-fq", 9, Instant.now(), code,
                DataUtils.formatKlineBars(daily, "日K线", "腾讯前复权", 60)));
            case KLINE_WEEKLY -> {
                var weekly = aggregate(daily, true);
                if (klineStore != null) {
                    try { klineStore.upsert(weekly, code, market, KlineStore.Period.WEEKLY); }
                    catch (Exception e) { /* best-effort */ }
                }
                yield List.of(new DataItem(DataCategory.MARKET, "weekly-kline",
                    "tencent-fq", 9, Instant.now(), code,
                    DataUtils.formatKlineBars(weekly, "周线", "腾讯前复权", 60)));
            }
            case KLINE_MONTHLY -> {
                var monthly = aggregate(daily, false);
                if (klineStore != null) {
                    try { klineStore.upsert(monthly, code, market, KlineStore.Period.MONTHLY); }
                    catch (Exception e) { /* best-effort */ }
                }
                yield List.of(new DataItem(DataCategory.MARKET, "monthly-kline",
                    "tencent-fq", 9, Instant.now(), code,
                    DataUtils.formatKlineBars(monthly, "月线", "腾讯前复权", 60)));
            }
            default -> List.of();
        };
    }

    /** 前复权日 K → 周/月 K 聚合（ISO 周口径，跨年正确处理）。 */
    static List<TencentFqKLineClient.TencentFqKLine> aggregate(
            List<TencentFqKLineClient.TencentFqKLine> daily, boolean weekly) {
        if (daily.isEmpty()) return List.of();
        var result = new ArrayList<TencentFqKLineClient.TencentFqKLine>();
        var it = daily.iterator();
        var b = it.next();
        BigDecimal open = b.open(), high = b.high(), low = b.low(), close = b.close();
        long volume = b.volume();
        String key = weekly ? weekKey(b.date()) : monthKey(b.date());
        LocalDate barDate = b.date();

        while (it.hasNext()) {
            var cur = it.next();
            String curKey = weekly ? weekKey(cur.date()) : monthKey(cur.date());
            if (!curKey.equals(key)) {
                result.add(new TencentFqKLineClient.TencentFqKLine(barDate, open, high, low, close, volume));
                open = cur.open(); high = cur.high(); low = cur.low();
                close = cur.close(); volume = cur.volume();
                key = curKey; barDate = cur.date();
            } else {
                if (cur.high().compareTo(high) > 0) high = cur.high();
                if (cur.low().compareTo(low) < 0) low = cur.low();
                volume += cur.volume();
                close = cur.close();
                barDate = cur.date();
            }
        }
        result.add(new TencentFqKLineClient.TencentFqKLine(barDate, open, high, low, close, volume));
        return result;
    }

    private static String weekKey(LocalDate d) {
        int yow = d.get(IsoFields.WEEK_BASED_YEAR);
        int wow = d.get(ChronoField.ALIGNED_WEEK_OF_YEAR);
        return yow + "-" + wow;
    }

    private static String monthKey(LocalDate d) {
        return d.getYear() + "-" + d.getMonthValue();
    }
}
