package com.jujin.agent.market.gateway;

import com.jujin.agent.market.index.StockInfoEnricher;

import com.jujin.agent.market.index.StockInfoIndex;

import com.jujin.agent.storage.Freshness;

import com.jujin.agent.market.client.TopicNormalizer;

import com.jujin.agent.market.client.GlobalQuote;

import com.jujin.agent.storage.KLineBar;

import com.jujin.agent.storage.StockInfo;

import com.jujin.agent.storage.StockIdentity;

import com.jujin.agent.storage.Market;

import com.jujin.agent.market.client.BaiduKLineClient;

import com.jujin.agent.market.client.TencentQuoteClient;

import com.jujin.agent.market.service.DataFeed;

import com.jujin.agent.market.adapter.DbKLineAdapter;
import com.jujin.agent.storage.db.KlineStore;
import com.jujin.agent.indicators.TechnicalSummary;
import com.jujin.agent.storage.model.DataItem;
import com.jujin.agent.storage.model.DataTopic;
import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import com.jujin.agent.storage.model.KlinePeriod;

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
public final class MarketDataGatewayImpl implements MarketDataGateway {

    private static final Logger LOG = LoggerFactory.getLogger(MarketDataGatewayImpl.class);

    private final KlineStore klineStore;
    private final DataFeed dataFeed;
    private final TencentQuoteClient quoteClient;
    private final BaiduKLineClient baiduKLineClient;
    private final StockInfoIndex stockInfoIndex;
    private final StockInfoEnricher stockInfoEnricher;

    public MarketDataGatewayImpl(@Inject KlineStore klineStore,
                       @Inject DataFeed dataFeed,
                       @Inject TencentQuoteClient quoteClient,
                       @Inject BaiduKLineClient baiduKLineClient,
                       @Inject StockInfoIndex stockInfoIndex,
                       @Inject StockInfoEnricher stockInfoEnricher) {
        this.klineStore = klineStore;
        this.dataFeed = dataFeed;
        this.quoteClient = quoteClient;
        this.baiduKLineClient = baiduKLineClient;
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
     * 只取稳定参考数据（交易所/板块/地区），<b>不含行业与概念标签</b>。
     *
     * <p>回测/历史诊断（asOfDate 非空）专用：行业与概念是<b>当前</b>快照
     * （Fuyao 无历史序列），注入历史日期的 prompt 等于把今天的分类答案
     * 递给过去的分析师——典型前视偏差。金融数据里 board/area 是挂牌属性
     * （一次性、不变），可安全用于任何日期；industry/conceptTags 会随申万
     * 重分类与题材轮转变化，必须省略而不是猜。
     *
     * <p>与 {@link TopicDataResolver} 在回放模式禁用 live fetch 同源：没有 asOf
     * 数据源就不给数据，比给错数据好。要还原该维度需接入申万行业变迁史
     * （历史行业归属 + 生效日期）后方可按 asOfDate 解析。
     */
    public StockInfo getStockInfoStable(StockIdentity stock) {
        return stockInfoIndex.getCore(stock);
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
        return getKLine(stock, KlinePeriod.DAILY, 250, Freshness.RECENT);
    }

    @Override
    public List<? extends KLineBar> getKLine(StockIdentity stock, String periodName) {
        KlinePeriod period = switch (periodName.toUpperCase()) {
            case "WEEKLY" -> KlinePeriod.WEEKLY;
            case "MONTHLY" -> KlinePeriod.MONTHLY;
            default -> KlinePeriod.DAILY;
        };
        return getKLine(stock, period, 250, Freshness.RECENT);
    }

    /** 获取 K 线数据（完整参数）。 */
    public List<? extends KLineBar> getKLine(StockIdentity stock,
                                              KlinePeriod period, int minBars,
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
     * <p>统一走 DataFeed 适配器优先级链 + 健康感知路由（与 DataBackfillService 同一入口）：
     * <ul>
     *   <li>CN: TickFlow → Mootdx（800 根原生日/周/月线）</li>
     *   <li>US: TickFlow → Sina（250 根，周/月线聚合）</li>
     *   <li>HK: TickFlow → Yahoo（2y）</li>
     * </ul>
     * 排除 db-kline：否则本地有窗口内数据链就停在缓存，网络刷新永不执行。
     * 全部适配器失败后 CN 兜底：Baidu HTTP（日线）/ 本地日线派生（周/月线）。
     * 适配器自身负责持久化到 KlineStore（upsert 按日期去重合并）。
     */
    private int fetchAndStoreKLine(String code, Market market, KlinePeriod period) {
        DataTopic topic = switch (period) {
            case WEEKLY -> DataTopic.KLINE_WEEKLY;
            case MONTHLY -> DataTopic.KLINE_MONTHLY;
            default -> DataTopic.KLINE_DAILY;
        };
        var items = dataFeed.fetch(topic, code, market, Set.of(DbKLineAdapter.NAME));
        if (!items.isEmpty()) return items.size();

        if (market == Market.CN) {
            if (period == KlinePeriod.DAILY) {
                // 全部适配器失败 → Baidu HTTP 兜底（与回填一致）
                try {
                    var bars = baiduKLineClient.fetch(code);
                    if (bars != null && !bars.isEmpty())
                        return klineStore.upsert(bars, code, market, period);
                } catch (Exception e) {
                    LOG.warn("Baidu K-line fallback failed for {}: {}", code, e.getMessage());
                }
            } else {
                // 周/月线兜底：从本地日线派生聚合（读原始价——周/月线与日线同为不复权口径）
                try {
                    var daily = klineStore.queryRaw(code, market, KlinePeriod.DAILY,
                        LocalDate.now().minusDays(1000), LocalDate.now());
                    if (daily != null && daily.size() >= 20) {
                        if (period == KlinePeriod.WEEKLY) {
                            var w = TechnicalSummary.computeWeekly(daily);
                            if (w != null && !w.bars().isEmpty())
                                return klineStore.upsert(w.bars(), code, market, period);
                        } else {
                            var m = TechnicalSummary.computeMonthly(daily);
                            if (m != null && !m.bars().isEmpty())
                                return klineStore.upsert(m.bars(), code, market, period);
                        }
                    }
                } catch (Exception e) {
                    LOG.warn("Derive {} K-line failed for {}: {}", period, code, e.getMessage());
                }
            }
        }
        return 0;
    }
}
