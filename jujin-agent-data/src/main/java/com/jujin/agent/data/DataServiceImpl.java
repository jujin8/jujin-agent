package com.jujin.agent.data;

import com.jujin.agent.data.db.KlineStore;
import com.jujin.agent.data.model.DataItem;
import com.jujin.agent.data.model.DataTopic;
import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.Collections;
import java.util.List;

/**
 * 统一数据服务 — 消费端只需声明需要什么数据，数据层负责本地检索、过期判断、自动补充和持久化。
 *
 * <p>每个 getter 方法遵循相同的 read-through cache 模式：
 * <ol>
 *   <li>查本地存储
 *   <li>判断数据新鲜度是否满足 {@link Freshness} 要求
 *   <li>满足 → 直接返回
 *   <li>不满足 → 从外部数据源采集 → 持久化 → 返回最新数据
 * </ol>
 *
 * <p>数据层内部实现细节对消费端完全不透明。
 */
public final class DataServiceImpl implements DataService {

    private static final Logger LOG = LoggerFactory.getLogger(DataServiceImpl.class);

    private final KlineStore klineStore;
    private final DataFeed dataFeed;
    private final TencentQuoteClient quoteClient;
    private final MootdxClient mootdxClient;
    private final BaiduKLineClient baiduKLineClient;
    private final UsKLineClient usKLineClient;
    private final HkKLineClient hkKLineClient;
    private final StockInfoIndex stockInfoIndex;
    private final StockInfoEnricher stockInfoEnricher;

    public DataServiceImpl(@Inject KlineStore klineStore,
                       @Inject DataFeed dataFeed,
                       @Inject TencentQuoteClient quoteClient,
                       @Inject MootdxClient mootdxClient,
                       @Inject BaiduKLineClient baiduKLineClient,
                       @Inject UsKLineClient usKLineClient,
                       @Inject HkKLineClient hkKLineClient,
                       @Inject StockInfoIndex stockInfoIndex,
                       @Inject StockInfoEnricher stockInfoEnricher) {
        this.klineStore = klineStore;
        this.dataFeed = dataFeed;
        this.quoteClient = quoteClient;
        this.mootdxClient = mootdxClient;
        this.baiduKLineClient = baiduKLineClient;
        this.usKLineClient = usKLineClient;
        this.hkKLineClient = hkKLineClient;
        this.stockInfoIndex = stockInfoIndex;
        this.stockInfoEnricher = stockInfoEnricher;
    }

    // ═══════════════════════════════════════════════════════════════
    // 公开 API — 统一使用 StockIdentity
    // ═══════════════════════════════════════════════════════════════

    /** 从目录解析 StockIdentity（补全名称）。 */
    public StockIdentity resolveIdentity(String code, Market market) {
        var id = stockInfoIndex.getIdentity(code);
        return id != null ? id : StockIdentity.of(code, market);
    }

    /** 获取股票名称 — StockIdentity.name() 通常已就绪。 */
    public String getStockName(StockIdentity stock) {
        return stock.name();
    }

    /**
     * 获取股票完整参考信息 — 组装 StockInfoIndex（核心字段）+ StockInfoEnricher（行业/概念）。
     *
     * <p>核心字段（exchange/board/area）始终填充。行业/概念来自缓存，
     * 未富化时为 null/空列表。需要确保富化时调用 {@link #enrichStockInfo}。
     */
    public StockInfo getStockInfo(StockIdentity stock) {
        var core = stockInfoIndex.getCore(stock);
        if (core == null) return null;
        var cached = stockInfoEnricher.peekCache(stock.code());
        if (cached != null && !cached.industry().isBlank()) {
            return core.enrich(cached.industry(), cached.conceptTags());
        }
        return core;
    }

    /**
     * 获取富化后的 StockInfo（含行业和概念标签）。
     * 触发 FuyaoClient API 调用（如缓存未命中）。结果持久化并缓存。
     */
    public StockInfo enrichStockInfo(StockIdentity stock) {
        var core = stockInfoIndex.getCore(stock);
        if (core == null) return null;
        var entry = stockInfoEnricher.enrich(stock);
        return core.enrich(entry.industry(), entry.conceptTags());
    }

    /** 获取 K 线（默认日线 + 250 根 + 容忍 3 天）。 */
    public List<? extends KLineBar> getKLine(StockIdentity stock) {
        return getKLine(stock, KlineStore.Period.DAILY, 250, Freshness.RECENT);
    }

    @Override
    public List<? extends KLineBar> getKLine(StockIdentity stock, String periodName) {
        KlineStore.Period period = switch (periodName.toUpperCase()) {
            case "WEEKLY" -> KlineStore.Period.WEEKLY;
            case "MONTHLY" -> KlineStore.Period.MONTHLY;
            default -> KlineStore.Period.DAILY;
        };
        return getKLine(stock, period, 250, Freshness.RECENT);
    }

    /** 获取 K 线数据（完整参数）。 */
    public List<? extends KLineBar> getKLine(StockIdentity stock,
                                              KlineStore.Period period, int minBars,
                                              Freshness freshness) {
        LocalDate to = LocalDate.now();
        LocalDate from = to.minusDays(minBars + 10L);
        var code = stock.code(); var market = stock.market();
        var bars = klineStore.query(code, market, period, from, to);

        if (isFreshEnough(bars, freshness)) return bars;

        try {
            // 无论 fetched 计数如何都重查：fetchAndStoreKLine 可能经
            // 派生/数据源路径成功写入（历史缺陷：fetched>0 门控导致
            // US/HK/周月线路径刷新后仍返回旧数据）
            fetchAndStoreKLine(code, market, period);
            bars = klineStore.query(code, market, period, from, to);
        } catch (Exception e) {
            LOG.warn("Failed to refresh K-line for {}: {}", code, e.getMessage());
        }
        return bars;
    }

    /** 获取实时行情（含 PE/PB）。 */
    public GlobalQuote getQuote(StockIdentity stock) {
        try {
            return quoteClient.fetchOne(stock);
        } catch (Exception e) {
            LOG.warn("Quote fetch failed for {}: {}", stock.code(), e.getMessage());
            return null;
        }
    }

    /** 获取数据项（基本面、新闻、情绪等）。 */
    public DataItem getData(DataTopic topic, StockIdentity stock) {
        try {
            return dataFeed.collect(topic, stock.code(), stock.market());
        } catch (Exception e) {
            LOG.warn("Data fetch failed for {} topic={}: {}", stock.code(), topic, e.getMessage());
            return TopicNormalizer.normalize(topic, Collections.emptyList());
        }
    }

    // ═══════════════════════════════════════════════════════════════
    // 内部方法
    // ═══════════════════════════════════════════════════════════════

    /** 判断 K 线数据新鲜度是否满足要求。 */
    private static boolean isFreshEnough(List<? extends KLineBar> bars, Freshness freshness) {
        if (bars == null || bars.isEmpty()) return false;
        if (freshness == Freshness.REALTIME) return false; // K 线不支持实时
        if (freshness == Freshness.ANY) return true;
        LocalDate latest = bars.get(bars.size() - 1).date();
        if (latest == null) return false;
        return ChronoUnit.DAYS.between(latest, LocalDate.now()) <= freshness.maxDays();
    }

    /**
     * 从外部采集 K 线并持久化，返回新增条数。
     *
     * <p>CN 日线：Mootdx → Baidu 兜底；CN 周/月线：由日线派生聚合；
     * US/HK：直连客户端（Yahoo 源）。修复：此前 US/HK/周月线路径恒返回 0
     * 且只走不落盘的 collect，导致 getKLine 刷新后仍返回旧数据。
     */
    private int fetchAndStoreKLine(String code, Market market, KlineStore.Period period) {
        if (market == Market.CN) {
            if (period == KlineStore.Period.DAILY) {
                try {
                    var fetched = mootdxClient.kline(code, MootdxClient.Period.DAILY, 300);
                    if (fetched != null && !fetched.isEmpty()) {
                        return klineStore.upsert(fetched, code, market, period);
                    }
                } catch (Exception e) {
                    LOG.warn("Mootdx K-line fetch failed for {}: {}", code, e.getMessage());
                }
                // Mootdx 失败 → Baidu HTTP 兜底（与回填一致）
                try {
                    var bars = baiduKLineClient.fetch(code);
                    if (bars != null && !bars.isEmpty()) {
                        return klineStore.upsert(bars, code, market, period);
                    }
                } catch (Exception e) {
                    LOG.warn("Baidu K-line fallback failed for {}: {}", code, e.getMessage());
                }
            } else {
                // 周/月线：由日线派生聚合（与 DataBackfillService.derivePeriodFromDaily 一致）
                try {
                    var daily = klineStore.query(code, market, KlineStore.Period.DAILY,
                        LocalDate.now().minusDays(1000), LocalDate.now());
                    if (daily != null && daily.size() >= 20) {
                        if (period == KlineStore.Period.WEEKLY) {
                            var w = com.jujin.agent.data.indicator.TechnicalSummary.computeWeekly(daily);
                            if (w != null && !w.bars().isEmpty())
                                return klineStore.upsert(w.bars(), code, market, period);
                        } else {
                            var m = com.jujin.agent.data.indicator.TechnicalSummary.computeMonthly(daily);
                            if (m != null && !m.bars().isEmpty())
                                return klineStore.upsert(m.bars(), code, market, period);
                        }
                    }
                } catch (Exception e) {
                    LOG.warn("Derive {} K-line failed for {}: {}", period, code, e.getMessage());
                }
            }
            return 0;
        }
        if (market == Market.US) {
            try {
                var bars = usKLineClient.fetch(code);
                if (bars != null && !bars.isEmpty())
                    return klineStore.upsert(bars, code, market, period);
            } catch (Exception e) {
                LOG.warn("US K-line fetch failed for {}: {}", code, e.getMessage());
            }
            return 0;
        }
        if (market == Market.HK) {
            try {
                var bars = hkKLineClient.fetchHk(code, "2y");
                if (bars != null && !bars.isEmpty())
                    return klineStore.upsert(bars, code, market, period);
            } catch (Exception e) {
                LOG.warn("HK K-line fetch failed for {}: {}", code, e.getMessage());
            }
            return 0;
        }
        return 0;
    }
}
