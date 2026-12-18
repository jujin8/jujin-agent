package com.jujin.agent.local.market.gateway;

import com.jujin.agent.local.market.index.StockInfoEnricher;

import com.jujin.agent.local.market.index.StockInfoIndex;

import com.jujin.agent.config.Freshness;

import com.jujin.agent.market.client.TopicNormalizer;

import com.jujin.agent.market.model.GlobalQuote;

import com.jujin.agent.storage.KLineBar;

import com.jujin.agent.storage.StockInfo;

import com.jujin.agent.storage.StockIdentity;

import com.jujin.agent.storage.Market;


import com.jujin.agent.market.port.LatestQuotePort;
import com.jujin.agent.market.port.MarketDataGateway;

import com.jujin.agent.market.source.MarketDataFeed;

import com.jujin.agent.local.market.adapter.DbKLineAdapter;
import com.jujin.agent.storage.port.KlineReadPort;
import com.jujin.agent.indicators.TechnicalSummary;
import com.jujin.agent.storage.model.DataItem;
import com.jujin.agent.storage.model.DataTopic;
import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.jujin.agent.storage.MarketTime;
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

    private final KlineReadPort klines;
    private final MarketDataFeed dataFeed;
    private final LatestQuotePort quoteClient;
    private final StockInfoIndex stockInfoIndex;
    private final StockInfoEnricher stockInfoEnricher;
    /** 派生 K 线写库入口（已标准化为手/万元，禁止绕过）。 */
    private final com.jujin.agent.local.market.normalize.MarketBarIngestor ingestor;

    public MarketDataGatewayImpl(@Inject KlineReadPort klines,
                       @Inject MarketDataFeed dataFeed,
                       @Inject LatestQuotePort quoteClient,
                       @Inject StockInfoIndex stockInfoIndex,
                       @Inject StockInfoEnricher stockInfoEnricher,
                       @Inject com.jujin.agent.local.market.normalize.MarketBarIngestor ingestor) {
        this.klines = klines;
        this.dataFeed = dataFeed;
        this.quoteClient = quoteClient;
        this.stockInfoIndex = stockInfoIndex;
        this.stockInfoEnricher = stockInfoEnricher;
        this.ingestor = ingestor;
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
            case "DAILY" -> KlinePeriod.DAILY;
            // 存储编码 D/W/M 走统一解析；未知值仍回退日线（保持旧行为）
            default -> KlinePeriod.ofCode(periodName);
        };
        return getKLine(stock, period, 250, Freshness.RECENT);
    }

    /** 获取 K 线数据（完整参数）。 */
    public List<? extends KLineBar> getKLine(StockIdentity stock,
                                              KlinePeriod period, int minBars,
                                              Freshness freshness) {
        LocalDate to = MarketTime.today(stock.market());
        LocalDate from = to.minusDays(minBars + 10L);
        var code = stock.code(); var market = stock.market();
        var bars = klines.query(code, market, period, from, to);

        if (isFreshEnough(bars, freshness, market)) return bars;

        try {
            // 无论 fetched 计数如何都重查：fetchAndStoreKLine 可能经
            // 派生/数据源路径成功写入（历史缺陷：fetched>0 门控导致
            // US/HK/周月线路径刷新后仍返回旧数据）
            fetchAndStoreKLine(code, market, period);
            bars = klines.query(code, market, period, from, to);
        } catch (Exception e) {
            LOG.warn("Failed to refresh K-line for {}: {}", code, e.getMessage());
        }
        return bars;
    }

    /** 获取实时行情（含 PE/PB）。 */
    public GlobalQuote getQuote(StockIdentity stock) {
        try {
            return quoteClient.latest(stock);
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
    private static boolean isFreshEnough(List<? extends KLineBar> bars, Freshness freshness, Market market) {
        if (bars == null || bars.isEmpty()) return false;
        if (freshness == Freshness.REALTIME) return false; // K 线不支持实时
        if (freshness == Freshness.ANY) return true;
        LocalDate latest = bars.get(bars.size() - 1).date();
        if (latest == null) return false;
        return ChronoUnit.DAYS.between(latest, MarketTime.today(market)) <= freshness.maxDays();
    }

    /**
     * 从外部采集 K 线并持久化，返回新增条数。
     *
     * <p>统一走 MarketDataFeed 适配器优先级链 + 健康感知路由（与 DataBackfillService 同一入口）：
     * <ul>
     *   <li>CN: TickFlow / 腾讯前复权日 K</li>
     *   <li>US: TickFlow → Sina（250 根，周/月线聚合）</li>
     *   <li>HK: TickFlow → Yahoo（2y）</li>
     * </ul>
     * 排除 db-kline：否则本地有窗口内数据链就停在缓存，网络刷新永不执行。
     * 全部适配器失败后 CN 兜底：本地日线派生（周/月线）。
     * 适配器自身负责写入 K 线存储（upsert 按日期去重合并）；Gateway 只通过读端口查询。
     */
    private int fetchAndStoreKLine(String code, Market market, KlinePeriod period) {
        DataTopic topic = switch (period) {
            case WEEKLY -> DataTopic.KLINE_WEEKLY;
            case MONTHLY -> DataTopic.KLINE_MONTHLY;
            default -> DataTopic.KLINE_DAILY;
        };
        var items = dataFeed.fetch(topic, code, market, Set.of(DbKLineAdapter.NAME));
        if (!items.isEmpty()) return items.size();

        if (market == Market.CN && period != KlinePeriod.DAILY) {
            // 周/月线兜底：从本地日线派生聚合（读原始价——周/月线与日线同为不复权口径）
            try {
                var daily = klines.queryRaw(code, market, KlinePeriod.DAILY,
                    MarketTime.today(market).minusDays(1000), MarketTime.today(market));
                if (daily != null && daily.size() >= 20) {
                    if (period == KlinePeriod.WEEKLY) {
                        var w = TechnicalSummary.computeWeekly(daily);
                        if (w != null && !w.bars().isEmpty())
                            return ingestor.ingestDerived("gateway-derived", code, market,
                                period, w.bars(), java.time.Instant.now(), null);
                    } else {
                        var m = TechnicalSummary.computeMonthly(daily);
                        if (m != null && !m.bars().isEmpty())
                            return ingestor.ingestDerived("gateway-derived", code, market,
                                period, m.bars(), java.time.Instant.now(), null);
                    }
                }
            } catch (Exception e) {
                LOG.warn("Derive {} K-line failed for {}: {}", period, code, e.getMessage());
            }
        }
        return 0;
    }
}
