package com.jujin.agent.data.adapter;

import com.jujin.agent.data.DataUtils;
import com.jujin.agent.data.EastMoneyDividendClient;
import com.jujin.agent.data.KLineAmountEnricher;
import com.jujin.agent.data.Market;
import com.jujin.agent.data.KLineBar;
import com.jujin.agent.data.TencentFqKLineClient;
import com.jujin.agent.data.db.AdjFactorStore;
import com.jujin.agent.data.db.KlineStore;
import com.jujin.agent.data.model.DataCategory;
import com.jujin.agent.data.model.DataItem;
import com.jujin.agent.data.model.DataTopic;
import com.jujin.agent.data.spi.SourceAdapter;
import com.jujin.freeway.ioc.annotation.Inject;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoField;
import java.time.temporal.IsoFields;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * 腾讯 K 线适配器（A 股 CN，方案 A）— {@code ifzq.gtimg.cn/appstock/app/fqkline} + 东财分红。
 *
 * <p><b>CN 市场 K 线唯一持久化来源</b>：存储<b>不复权真实价</b>（永不漂移），
 * 复权因子由东财分红送转记录推导存 {@link AdjFactorStore}，
 * 读取时 {@link KlineStore} 按累计因子转前复权（见 KlineStore.query）。
 * 新分红后只需追加因子变化点，无需重采全历史（方案 A）。
 *
 * <p>周/月 K 由真实价日 K 聚合；读取时同样按因子转前复权。
 */
public final class TencentFqKLineAdapter implements SourceAdapter {

    private static final Logger LOG = LoggerFactory.getLogger(TencentFqKLineAdapter.class);
    private final TencentFqKLineClient client;
    private final EastMoneyDividendClient dividendClient;
    private final KLineAmountEnricher amountEnricher;
    private final AdjFactorStore adjFactorStore;
    private final KlineStore klineStore;
    private static final LocalDate HIST_START = LocalDate.of(2015, 1, 1);

    @Inject
    public TencentFqKLineAdapter(TencentFqKLineClient client, EastMoneyDividendClient dividendClient,
                                 KLineAmountEnricher amountEnricher,
                                 AdjFactorStore adjFactorStore, KlineStore klineStore) {
        this.client = client;
        this.dividendClient = dividendClient;
        this.amountEnricher = amountEnricher;
        this.klineStore = klineStore;
        this.adjFactorStore = adjFactorStore;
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
        var daily = client.fetchRaw(code, market, HIST_START, LocalDate.now());
        if (daily.isEmpty()) return List.of();

        // 字段级源组合：OHLCV 腾讯真实价 + amount 东财真实成交额（失败降级为估算）。
        var enriched = amountEnricher != null
            ? amountEnricher.enrich(code, market, daily)
            : List.copyOf(daily);

        if (klineStore != null) {
            try { klineStore.upsert(enriched, code, market, KlineStore.Period.DAILY); }
            catch (Exception e) { /* best-effort persist */ }
        }
        refreshFactors(code, market, daily);

        return switch (topic) {
            case KLINE_DAILY -> List.of(new DataItem(DataCategory.MARKET, "kline",
                "tencent-fq", 9, Instant.now(), code,
                DataUtils.formatKlineBars(enriched, "日K线", "腾讯真实价+东财成交额", 60)));
            case KLINE_WEEKLY -> {
                var weekly = aggregate(enriched, true);
                if (klineStore != null) {
                    try { klineStore.upsert(weekly, code, market, KlineStore.Period.WEEKLY); }
                    catch (Exception e) { /* best-effort */ }
                }
                yield List.of(new DataItem(DataCategory.MARKET, "weekly-kline",
                    "tencent-fq", 9, Instant.now(), code,
                    DataUtils.formatKlineBars(weekly, "周线", "腾讯真实价+东财成交额", 60)));
            }
            case KLINE_MONTHLY -> {
                var monthly = aggregate(enriched, false);
                if (klineStore != null) {
                    try { klineStore.upsert(monthly, code, market, KlineStore.Period.MONTHLY); }
                    catch (Exception e) { /* best-effort */ }
                }
                yield List.of(new DataItem(DataCategory.MARKET, "monthly-kline",
                    "tencent-fq", 9, Instant.now(), code,
                    DataUtils.formatKlineBars(monthly, "月线", "腾讯真实价+东财成交额", 60)));
            }
            default -> List.of();
        };
    }

    /** 从东财分红记录 + 真实价日 K 推导标准累计因子，更新 AdjFactorStore（幂等）。 */
    private void refreshFactors(String code, Market market, List<TencentFqKLineClient.TencentFqKLine> daily) {
        if (adjFactorStore == null || dividendClient == null) return;
        try {
            var divs = dividendClient.fetchDividends(code);
            if (divs.isEmpty()) return;
            var points = AdjFactorStore.buildFromDividends(daily, divs);
            if (!points.isEmpty()) {
                adjFactorStore.save(code, market, points);
            }
        } catch (Exception e) {
            // 因子推导失败不阻断 K 线写入；下次采集重试
            LOG.warn("refresh adj factor failed for {}: {}", code, e.getMessage());
        }
    }

    /**
     * 前复权日 K → 周/月 K 聚合（ISO 周口径，跨年正确处理）。
     * 成交额按周期求和（保留东财真实 amount，估算值同样求和），返回含真实 amount 的包装 bar。
     */
    static List<KLineBar> aggregate(List<? extends KLineBar> daily, boolean weekly) {
        if (daily.isEmpty()) return List.of();
        var result = new ArrayList<KLineBar>();
        var it = daily.iterator();
        var b = it.next();
        BigDecimal open = b.open(), high = b.high(), low = b.low(), close = b.close();
        long volume = b.volume();
        BigDecimal amount = b.amount();
        String key = weekly ? weekKey(b.date()) : monthKey(b.date());
        LocalDate barDate = b.date();

        while (it.hasNext()) {
            var cur = it.next();
            String curKey = weekly ? weekKey(cur.date()) : monthKey(cur.date());
            if (!curKey.equals(key)) {
                result.add(new KLineAmountEnricher.BarWithAmount(
                    new TencentFqKLineClient.TencentFqKLine(barDate, open, high, low, close, volume), amount));
                open = cur.open(); high = cur.high(); low = cur.low();
                close = cur.close(); volume = cur.volume(); amount = cur.amount();
                key = curKey; barDate = cur.date();
            } else {
                if (cur.high().compareTo(high) > 0) high = cur.high();
                if (cur.low().compareTo(low) < 0) low = cur.low();
                volume += cur.volume();
                amount = amount.add(cur.amount());
                close = cur.close();
                barDate = cur.date();
            }
        }
        result.add(new KLineAmountEnricher.BarWithAmount(
            new TencentFqKLineClient.TencentFqKLine(barDate, open, high, low, close, volume), amount));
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
