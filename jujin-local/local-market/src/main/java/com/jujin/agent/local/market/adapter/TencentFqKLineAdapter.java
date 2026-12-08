package com.jujin.agent.local.market.adapter;

import com.jujin.agent.config.DataUtils;
import com.jujin.agent.local.market.derive.AdjFactorBuilder;
import com.jujin.agent.market.client.EastMoneyDividendClient;
import com.jujin.agent.market.client.SinaAdjFactorClient;
import com.jujin.agent.local.market.derive.KLineAmountEnricher;
import com.jujin.agent.storage.Market;
import com.jujin.agent.storage.KLineBar;
import com.jujin.agent.market.client.TencentFqKLineClient;
import com.jujin.agent.local.storage.db.AdjFactorStore;
import com.jujin.agent.storage.model.DataCategory;
import com.jujin.agent.storage.model.DataItem;
import com.jujin.agent.storage.model.DataTopic;
import com.jujin.agent.market.spi.SourceAdapter;
import com.jujin.agent.market.spi.SourceDescriptor;
import com.jujin.agent.local.market.normalize.MarketBarIngestor;
import com.jujin.freeway.ioc.annotation.Inject;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.IsoFields;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import com.jujin.agent.storage.model.KlinePeriod;
import com.jujin.agent.storage.port.FactorPoint;
import com.jujin.agent.storage.port.AdjFactorPort;
import com.jujin.agent.storage.port.AdjFactorWritePort;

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
    private final AdjFactorPort adjFactorReader;
    private final AdjFactorWritePort adjFactorWriter;
    private final MarketBarIngestor ingestor;
    private final SinaAdjFactorClient sinaClient;
    private static final LocalDate HIST_START = LocalDate.of(2015, 1, 1);

    /** 兼容旧构造：同一个 AdjFactorStore 同时承担读写。 */
    public TencentFqKLineAdapter(TencentFqKLineClient client, EastMoneyDividendClient dividendClient,
                                 KLineAmountEnricher amountEnricher,
                                 AdjFactorStore adjFactorStore, MarketBarIngestor ingestor,
                                 SinaAdjFactorClient sinaClient) {
        this(client, dividendClient, amountEnricher, adjFactorStore, adjFactorStore,
            ingestor, sinaClient);
    }

    @Inject
    public TencentFqKLineAdapter(TencentFqKLineClient client, EastMoneyDividendClient dividendClient,
                                 KLineAmountEnricher amountEnricher,
                                 AdjFactorPort adjFactorReader, AdjFactorWritePort adjFactorWriter,
                                 MarketBarIngestor ingestor, SinaAdjFactorClient sinaClient) {
        this.client = client;
        this.dividendClient = dividendClient;
        this.amountEnricher = amountEnricher;
        this.ingestor = ingestor;
        this.adjFactorReader = adjFactorReader;
        this.adjFactorWriter = adjFactorWriter;
        this.sinaClient = sinaClient;
    }

    @Override public String name() { return "tencent-fq-kline"; }
    @Override public Set<DataTopic> topics() { return Set.of(DataTopic.KLINE_DAILY, DataTopic.KLINE_WEEKLY, DataTopic.KLINE_MONTHLY); }
    @Override public Set<Market> markets() { return Set.of(Market.CN); }

    /**
     * CN 主源的静态口径声明 —— 回填/指数采集等写路径复用同一份声明，
     * 避免"同一来源两套单位"。禁止在这些路径自造 descriptor。
     */
    public static SourceDescriptor rawDescriptor() {
        return new SourceDescriptor("tencent-fq-kline", SourceDescriptor.Mode.LIVE,
            SourceDescriptor.AsOfMode.STORAGE, SourceDescriptor.CostTier.FREE,
            java.util.Set.of(Market.CN),
            SourceDescriptor.PriceAdjustment.RAW,
            SourceDescriptor.VolumeUnit.LOTS,
            SourceDescriptor.AmountUnit.YUAN,
            "CNY", null,
            "CN K 线主源；不复权真实价（读取时前复权），经 MarketBarIngestor 写入 CN");
    }

    /** CN K 线首选源：存不复权真实价，读取时按因子前复权；唯一经 ingestor 写库的 CN 主源。 */
    @Override
    public SourceDescriptor descriptor() {
        return rawDescriptor();
    }

    @Override
    public List<DataItem> fetch(DataTopic topic, String code, Market market) throws Exception {
        return fetch(topic, code, market, null);
    }

    @Override
    public List<DataItem> fetch(DataTopic topic, String code, Market market, LocalDate asOfDate) throws Exception {
        // 回测/历史模式：禁止 live fetch（防未来数据泄漏），历史由 TopicDataResolver 按 asOf 读取。
        if (asOfDate != null) return List.of();
        var daily = client.fetchRaw(code, market, HIST_START, LocalDate.now());
        if (daily.isEmpty()) return List.of();

        // 字段级源组合：OHLCV 腾讯真实价 + amount 东财真实成交额（失败降级为估算）。
        var enriched = amountEnricher != null
            ? amountEnricher.enrich(code, market, daily)
            : List.copyOf(daily);

        persist(code, market, KlinePeriod.DAILY, enriched);
        refreshFactors(code, market, daily);

        return switch (topic) {
            case KLINE_DAILY -> List.of(new DataItem(DataCategory.MARKET, "kline",
                "tencent-fq", 9, Instant.now(), code,
                DataUtils.formatKlineBars(enriched, "日K线", "腾讯真实价+东财成交额", 60)));
            case KLINE_WEEKLY -> {
                var weekly = aggregate(enriched, true);
                persist(code, market, KlinePeriod.WEEKLY, weekly);
                yield List.of(new DataItem(DataCategory.MARKET, "weekly-kline",
                    "tencent-fq", 9, Instant.now(), code,
                    DataUtils.formatKlineBars(weekly, "周线", "腾讯真实价+东财成交额", 60)));
            }
            case KLINE_MONTHLY -> {
                var monthly = aggregate(enriched, false);
                persist(code, market, KlinePeriod.MONTHLY, monthly);
                yield List.of(new DataItem(DataCategory.MARKET, "monthly-kline",
                    "tencent-fq", 9, Instant.now(), code,
                    DataUtils.formatKlineBars(monthly, "月线", "腾讯真实价+东财成交额", 60)));
            }
            default -> List.of();
        };
    }

    /**
     * 统一写库：所有适配器（含本适配器）都经 {@link MarketBarIngestor} 归一化后落 KlineStore。
     * 失败只记 warn，不阻断本次取数（数据可由下次采集补齐）。
     */
    private void persist(String code, Market market, KlinePeriod period,
                         java.util.List<? extends KLineBar> bars) {
        if (ingestor == null || !descriptor().writeBackMarkets().contains(market)) return;
        try {
            ingestor.ingest(descriptor(), code, market, period, bars, "tencent-fq", java.time.Instant.now(), null);
        } catch (Exception e) {
            LOG.warn("K-line ingest rejected for {} {} {}: {}", code, market, period, e.getMessage());
        }
    }

    /**
     * 从东财分红记录 + 新浪 qfq 幅度 + 真实价日 K 推导标准累计因子，更新
     * {@link AdjFactorStore}（幂等）。
     *
     * <p><b>必须与全市场重推（{@code AdjFactorRebuildService}）同口径</b>：本方法在
     * 实时采集路径上运行，旧的纯东财推导（{@code AdjFactorStore.buildFromDividends}）
     * 会在这里把重推出来的合并因子覆盖回旧口径 —— 即使重推成功也留不住
     * （2026-10-16 核验发现的第二条静默回退路径）。故：
     * <ul>
     *   <li>幅度源不可用时<b>直接返回、不写盘</b>（保留现有因子，等重推/下次采集）；</li>
     *   <li>与磁盘逐点一致时不重复写（{@link AdjFactorStore#samePoints}）。</li>
     * </ul>
     */
    private void refreshFactors(String code, Market market, List<TencentFqKLineClient.TencentFqKLine> daily) {
        if (adjFactorReader == null || adjFactorWriter == null
                || dividendClient == null || sinaClient == null) return;
        try {
            var divs = dividendClient.fetchDividends(code);
            if (divs.isEmpty()) return;
            List<FactorPoint> magnitude = sinaClient.fetchCn(code).stream()
                .map(p -> new FactorPoint(p.date(), p.factor()))
                .toList();
            if (magnitude.isEmpty()) {
                LOG.warn("[adj-factor] {} 幅度源(新浪)无数据，保留现有因子（不覆盖，防口径回退）", code);
                return;
            }
            var built = AdjFactorBuilder.buildDetailed(divs, daily, magnitude);
            if (!built.mergedTrusted()) {
                // 闸门拦下 → 保留现有因子，绝不用退路口径覆盖磁盘内容
                LOG.warn("[adj-factor] {} {} → 保留现有因子（不覆盖）", code, built.note());
                return;
            }
            var points = built.points();
            if (points.isEmpty()) return;
            if (AdjFactorWritePort.samePoints(adjFactorReader.points(code), points)) return;
            adjFactorWriter.save(code, market, points);
        } catch (Exception e) {
            // 因子推导失败不阻断 K 线写入；下次采集/重推重试
            LOG.warn("refresh adj factor failed for {}: {}", code, e.getMessage());
        }
    }

    /**
     * 不复权日 K → 周/月 K 聚合（ISO 周口径，跨年正确处理）。
     * 注：本版仍在适配器内聚合后经 ingestor 归一化；后续统一改为从 CanonicalBar 集中派生。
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

    /**
     * ISO 周键（周一为一周之始）。
     *
     * <p>修复（2026-10-19）：旧实现混用 {@code IsoFields.WEEK_BASED_YEAR} 与
     * {@code ChronoField.ALIGNED_WEEK_OF_YEAR}——后者是"自 1 月 1 日起每 7 天一块"的
     * 对齐周，跨年周边界与 ISO 周不一致，会产出跨两个自然周的错位周线。
     * 现与 {@code TechnicalSummary.computeWeekly} 的 {@code YYYY-'W'ww} 口径对齐。
     */
    private static String weekKey(LocalDate d) {
        int yow = d.get(IsoFields.WEEK_BASED_YEAR);
        int wow = d.get(IsoFields.WEEK_OF_WEEK_BASED_YEAR);
        return yow + "-" + wow;
    }

    private static String monthKey(LocalDate d) {
        return d.getYear() + "-" + d.getMonthValue();
    }
}
