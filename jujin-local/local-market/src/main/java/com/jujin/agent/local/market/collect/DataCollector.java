package com.jujin.agent.local.market.collect;

import com.jujin.agent.storage.MarketTime;

import com.jujin.agent.local.storage.db.AdjustmentDriftDetector;
import com.jujin.agent.storage.port.KlineReadPort;
import com.jujin.agent.local.storage.db.KlineStore;

import com.jujin.agent.market.event.DiagnosticContext;
import com.jujin.agent.market.event.MetricEvent;
import com.jujin.agent.market.event.NotifyEvent;
import com.jujin.agent.market.source.MarketDataFeed;
import com.jujin.agent.market.source.SourceRouteProfile;
import com.jujin.agent.local.market.normalize.MarketBarIngestor;
import com.jujin.agent.local.market.adapter.TencentFqKLineAdapter;
import com.jujin.agent.local.market.index.StockInfoIndex;
import com.jujin.agent.storage.model.DataTopic;
import com.jujin.freeway.ioc.event.EventBus;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.jujin.agent.storage.Market;
import com.jujin.agent.account.port.WatchlistPort;

import java.io.IOException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import com.jujin.agent.market.client.TencentFqKLineClient;
import com.jujin.agent.storage.model.KlinePeriod;

/**
 * Periodically collects K-line data via {@link MarketDataFeed} (multi-source failover).
 *
 * <p>Three tiers of collection:
 * <ul>
 *   <li><b>Watchlist</b> — user's watched stocks only, small set ({@link #collectWatchlist},
 *       {@link #collectWatchlistIfStale})</li>
 *   <li><b>Full market</b> — all ~5500 CN stocks ({@link #collectAll},
 *       {@link #collectAllIfStale})</li>
 * </ul>
 */
public final class DataCollector implements com.jujin.agent.market.source.MarketDataRefreshPort {

    private static final Logger LOG = LoggerFactory.getLogger(DataCollector.class);

    /**
     * 一次采集的计数结果 —— 让调用方能区分"没有需要刷的（skipped）"、
     * "刷了但网络无数据（failed）"和"股票列表为空（total=0）"。
     *
     * @param bars      写入的 K 线条数（成功源返回的非空结果数）
     * @param succeeded 至少取到一条数据的标的数
     * @param failed    尝试过但没有取到数据的标的数（重试后仍失败/0 条）
     * @param skipped   因"已足够新"被跳过的标的数（仅增量采集）
     * @param total     本次覆盖的标的数
     */
    public record CollectResult(int bars, int succeeded, int failed, int skipped, int total) {
        public static final CollectResult EMPTY = new CollectResult(0, 0, 0, 0, 0);
    }

    /** Throttle delay (ms) between individual stock collections to avoid rate-limiting. */
    /**
     * 单只之间的节流（毫秒）。**可配**：`-Djujin.collect.throttleMs=300`。
     *
     * <p>全市场 5,562 只一口气拉完，封禁风险主要不在并发而在**持续速率**；
     * 300ms 节流 ≈ 3 只/秒/线程，配合 4 并发约 13 req/s —— 保守但够用（60~90 分钟跑完）。
     */
    private static final long COLLECT_THROTTLE_MS =
        Long.getLong("jujin.collect.throttleMs", 300L);

    /** 全市场采集并行度（虚拟线程路数，需与数据源限速平衡）。 */
    /** 并发（`-Djujin.collect.parallelism=4`）。默认从 8 降到 4 —— 宁可慢，不要被封。 */
    private static final int COLLECT_PARALLELISM =
        Integer.getInteger("jujin.collect.parallelism", 4);

    private final MarketDataFeed dataFeed;
    private final KlineReadPort repo;
    private final MarketBarIngestor ingestor;
    private final WatchlistPort watchlistStore;
    private final StockInfoIndex stockInfoIndex;
    private final EventBus eventBus;
    private final com.jujin.agent.market.client.TencentFqKLineClient fqClient;

    /** 市场上下文指数（腾讯完整符号 → 本地存储代码）。 */
    private static final java.util.LinkedHashMap<String, String> INDEX_SYMBOLS = new java.util.LinkedHashMap<>();
    static {
        // 000001 与平安银行股票同码：指数只在 is_index=1 命名空间，股票读取仍走主目录。
        // 不要把它加入 IndexCatalog.CN_BENCHMARK_CODES（那会让股票 000001 被误路由到指数）。
        INDEX_SYMBOLS.put("sh000001", "000001"); // 上证指数 — 大盘全景
        INDEX_SYMBOLS.put("sh000905", "000905"); // 中证500 — REL_MOMENTUM / bullRelax 基准
        INDEX_SYMBOLS.put("sh000300", "000300"); // 沪深300
        INDEX_SYMBOLS.put("sh000016", "000016"); // 上证50
        INDEX_SYMBOLS.put("sh000906", "000906"); // 中证800
        INDEX_SYMBOLS.put("sz399001", "399001"); // 深证成指
        INDEX_SYMBOLS.put("sz399006", "399006"); // 创业板指
    }

    /** 兼容旧调用方的具体类型构造；生产走端口。 */
    public DataCollector(MarketDataFeed dataFeed, KlineStore repo, MarketBarIngestor ingestor,
                         WatchlistPort watchlistStore, StockInfoIndex stockInfoIndex,
                         EventBus eventBus,
                         com.jujin.agent.market.client.TencentFqKLineClient fqClient) {
        this(dataFeed, (KlineReadPort) repo, ingestor, watchlistStore, stockInfoIndex,
            eventBus, fqClient);
    }

    @com.jujin.freeway.ioc.annotation.Inject
    public DataCollector(MarketDataFeed dataFeed, KlineReadPort repo, MarketBarIngestor ingestor,
                         WatchlistPort watchlistStore, StockInfoIndex stockInfoIndex,
                         EventBus eventBus,
                         com.jujin.agent.market.client.TencentFqKLineClient fqClient) {
        this.dataFeed = java.util.Objects.requireNonNull(dataFeed, "dataFeed");
        this.repo = java.util.Objects.requireNonNull(repo, "repo");
        this.ingestor = ingestor;
        this.watchlistStore = java.util.Objects.requireNonNull(watchlistStore, "watchlistStore");
        this.stockInfoIndex = java.util.Objects.requireNonNull(stockInfoIndex, "stockInfoIndex");
        // 旧 @Inject 形态给 eventBus 传 null — 容器路径上采集进度/完成事件
        // 从未发过（SSE 进度、MetricsCollector 全潜伏）。
        this.eventBus = eventBus;
        this.fqClient = fqClient;
    }

    // ── Watchlist tier ──────────────────────────────────────────────────────

    /** 数据源台账（只读，委托 MarketDataFeed；供刷新入口校验 source id）。 */
    public java.util.List<com.jujin.agent.market.source.MarketDataFeed.SourceInfo> sources() {
        return dataFeed.sources();
    }

    /** Collect K-line for all watched stocks (no staleness check). */
    public int collectWatchlist(String accountId) {
        DiagnosticContext.put("task", "data-collection-watchlist");
        try {
            long startTime = System.currentTimeMillis();
            Set<String> stocks = watchlist(accountId);
            if (eventBus != null) eventBus.publishEvent(new NotifyEvent.DataCollectStarted(stocks.size()));
            int total = collectAllCodes(stocks, false, 0, SourceRouteProfile.QUALITY, Set.of(), Set.of()).bars();
            long durationMs = System.currentTimeMillis() - startTime;
            LOG.info("Watchlist collect: {} bars from {} stocks in {}ms", total, stocks.size(), durationMs);
            if (eventBus != null) {
                eventBus.publishEvent(new NotifyEvent.DataCollectDone(total, stocks.size()));
                eventBus.publishEvent(new MetricEvent.DataCollectionComplete(stocks.size(), durationMs));
            }
            return total;
        } finally {
            DiagnosticContext.remove("task");
        }
    }

    /**
     * Collect K-line for watched stocks whose latest stored bar is older than
     * {@code maxAgeDays}.
     */
    public int collectWatchlistIfStale(String accountId, int maxAgeDays) {
        DiagnosticContext.put("task", "data-collection-watchlist-stale");
        try {
            long startTime = System.currentTimeMillis();
            Set<String> stocks = watchlist(accountId);
            int total = collectIfStale(stocks, maxAgeDays, SourceRouteProfile.QUALITY, Set.of(), Set.of()).bars();
            long durationMs = System.currentTimeMillis() - startTime;
            LOG.info("Watchlist stale collect: {} bars from {} stocks in {}ms", total, stocks.size(), durationMs);
            if (eventBus != null) {
                eventBus.publishEvent(new NotifyEvent.DataCollectDone(total, stocks.size()));
                eventBus.publishEvent(new MetricEvent.DataCollectionComplete(stocks.size(), durationMs));
            }
            return total;
        } finally {
            DiagnosticContext.remove("task");
        }
    }

    // ── Full market tier ────────────────────────────────────────────────────

    /** Collect K-line for all ~5500 CN stocks (no staleness check). Heavy! */
    public int collectAll() {
        return collectAll(SourceRouteProfile.QUALITY, Set.of());
    }

    /** 带取源策略的全市场采集（profile 作用于每只票的 MarketDataFeed 路由）。 */
    public int collectAll(SourceRouteProfile profile) {
        return collectAll(profile, Set.of());
    }

    /** 带取源策略 + 适配器排除集的全市场采集（刷新 quote 时排除本地缓存源）。 */
    public int collectAll(SourceRouteProfile profile, Set<String> skipAdapters) {
        return collectAll(profile, skipAdapters, Set.of());
    }

    /** 带取源策略 + 排除集 + 允许集的全市场采集（允许集非空时只走这些源）。 */
    public int collectAll(SourceRouteProfile profile, Set<String> skipAdapters,
                          Set<String> onlyAdapters) {
        return collectAllResult(profile, skipAdapters, onlyAdapters).bars();
    }

    /** 全市场采集的详细计数（bars / 成功 / 失败 / 跳过 / 总数）。 */
    public CollectResult collectAllResult() {
        return collectAllResult(SourceRouteProfile.QUALITY, Set.of());
    }

    /** 全市场采集的详细计数（可指定 profile / 排除源）。 */
    public CollectResult collectAllResult(SourceRouteProfile profile, Set<String> skipAdapters) {
        return collectAllResult(profile, skipAdapters, Set.of());
    }

    /** 全市场采集的详细计数（可指定 profile / 排除源 / 允许源）。 */
    public CollectResult collectAllResult(SourceRouteProfile profile, Set<String> skipAdapters,
                                          Set<String> onlyAdapters) {
        DiagnosticContext.put("task", "data-collection-all");
        try {
            long startTime = System.currentTimeMillis();
            List<String> codes = allMarketCodes();
            var result = collectAllCodes(codes, true, 0, profile, skipAdapters, onlyAdapters);
            long durationMs = System.currentTimeMillis() - startTime;
            LOG.info("Full market collect: {} bars ({} ok / {} failed) from {} stocks in {}ms",
                result.bars(), result.succeeded(), result.failed(), codes.size(), durationMs);
            if (eventBus != null) {
                eventBus.publishEvent(new NotifyEvent.DataCollectDone(result.bars(), codes.size()));
                eventBus.publishEvent(new MetricEvent.DataCollectionComplete(codes.size(), durationMs));
            }
            return result;
        } finally {
            DiagnosticContext.remove("task");
        }
    }

    /**
     * Collect K-line for CN stocks whose latest stored bar is older than
     * {@code maxAgeDays}. Heavy but incremental.
     */
    public int collectAllIfStale(int maxAgeDays) {
        return collectAllIfStale(maxAgeDays, SourceRouteProfile.QUALITY, Set.of());
    }

    /** 带取源策略的增量全市场采集。 */
    public int collectAllIfStale(int maxAgeDays, SourceRouteProfile profile) {
        return collectAllIfStale(maxAgeDays, profile, Set.of());
    }

    /** 带取源策略 + 适配器排除集的增量全市场采集。 */
    public int collectAllIfStale(int maxAgeDays, SourceRouteProfile profile, Set<String> skipAdapters) {
        return collectAllIfStale(maxAgeDays, profile, skipAdapters, Set.of());
    }

    /** 带取源策略 + 排除集 + 允许集的增量全市场采集。 */
    public int collectAllIfStale(int maxAgeDays, SourceRouteProfile profile, Set<String> skipAdapters,
                                 Set<String> onlyAdapters) {
        return collectAllIfStaleResult(maxAgeDays, profile, skipAdapters, onlyAdapters).bars();
    }

    /** 增量全市场采集的详细计数（skipped = 已新鲜被跳过的标的数）。 */
    public CollectResult collectAllIfStaleResult(int maxAgeDays) {
        return collectAllIfStaleResult(maxAgeDays, SourceRouteProfile.QUALITY, Set.of());
    }

    /** 增量全市场采集的详细计数（可指定 profile / 排除源）。 */
    public CollectResult collectAllIfStaleResult(int maxAgeDays, SourceRouteProfile profile,
                                                 Set<String> skipAdapters) {
        return collectAllIfStaleResult(maxAgeDays, profile, skipAdapters, Set.of());
    }

    /** 增量全市场采集的详细计数（可指定 profile / 排除源 / 允许源）。 */
    public CollectResult collectAllIfStaleResult(int maxAgeDays, SourceRouteProfile profile,
                                                 Set<String> skipAdapters,
                                                 Set<String> onlyAdapters) {
        DiagnosticContext.put("task", "data-collection-all-stale");
        try {
            long startTime = System.currentTimeMillis();
            List<String> codes = allMarketCodes();
            var result = collectIfStale(codes, maxAgeDays, profile, skipAdapters, onlyAdapters);
            long durationMs = System.currentTimeMillis() - startTime;
            LOG.info("Full market stale collect: {} bars ({} ok / {} failed / {} skipped) "
                    + "from {} stocks in {}ms",
                result.bars(), result.succeeded(), result.failed(), result.skipped(),
                codes.size(), durationMs);
            if (eventBus != null) {
                eventBus.publishEvent(new NotifyEvent.DataCollectDone(result.bars(), codes.size()));
                eventBus.publishEvent(new MetricEvent.DataCollectionComplete(codes.size(), durationMs));
            }
            return result;
        } finally {
            DiagnosticContext.remove("task");
        }
    }

    // ── Internal helpers ────────────────────────────────────────────────────

    /** All CN stock codes from StockInfoIndex. */
    private List<String> allMarketCodes() {
        stockInfoIndex.ensureLoaded();
        return stockInfoIndex.allCnCodes();
    }

    /**
     * 复权基准失效检测 + 定向重采（2026-08 新增）。
     *
     * <p>前复权数据在股票除权后会整体过期（旧基准历史 + 新除权日真实价混合出
     * 超涨跌停跳空）。此方法检测全市场失效股票，仅对失效股全量重拉腾讯前复权，
     * 避免每次分红后盲目全市场重采。
     *
     * @return 重采的股票数（0 = 无失效股）
     */
    public int collectDrifted() {
        DiagnosticContext.put("task", "data-collection-drifted");
        try {
            List<String> codes = allMarketCodes();
            var detector = new AdjustmentDriftDetector(repo);
            var stale = detector.detectStale(codes);
            if (stale.isEmpty()) {
                LOG.info("Drifted collect: 无复权失效股票，跳过");
                return 0;
            }
            LOG.info("Drifted collect: {} 只复权失效，定向重采", stale.size());
            int total = 0;
            for (String code : stale) {
                try {
                    int n = collectIncremental(code, 300, SourceRouteProfile.QUALITY);
                    total += n;
                    throttle();
                } catch (Exception e) {
                    LOG.warn("Failed to recollect drifted {}: {}", code, e.getMessage());
                }
            }
            LOG.info("Drifted collect: {} bars from {} stocks", total, stale.size());
            if (eventBus != null)
                eventBus.publishEvent(new NotifyEvent.DataCollectDone(total, stale.size()));
            return total;
        } finally {
            DiagnosticContext.remove("task");
        }
    }

    /** Collect every code in the iterable, no staleness check. 虚拟线程并行（8 路），保留逐只限速。 */
    private CollectResult collectAllCodes(Iterable<String> codes, boolean throttleEach, int maxBars,
                                          SourceRouteProfile profile, Set<String> skipAdapters,
                                          Set<String> onlyAdapters) {
        var codeList = toList(codes);   // 物化一次，避免双重迭代计数
        final int totalCount = codeList.size();
        var results = new java.util.concurrent.ConcurrentHashMap<String, Integer>();
        var failed = new java.util.concurrent.ConcurrentLinkedQueue<String>();
        var sem = new java.util.concurrent.Semaphore(COLLECT_PARALLELISM);
        var counter = new java.util.concurrent.atomic.AtomicInteger();
        try (var executor = Executors.newThreadPerTaskExecutor(
                Thread.ofVirtual().name("kline-collect-", 0).factory())) {
            var futures = new java.util.ArrayList<CompletableFuture<Void>>(totalCount);
            for (String c : codeList) {
                futures.add(CompletableFuture.runAsync(() -> {
                    try {
                        sem.acquire();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                    try {
                        int n = collectIncremental(c, maxBars > 0 ? maxBars : 300, profile, skipAdapters, onlyAdapters);
                        if (n > 0) results.put(c, n);
                        else failed.add(c);
                        int i = counter.incrementAndGet();
                        if (eventBus != null)
                            eventBus.publishEvent(new NotifyEvent.DataCollectProgress(c, i, totalCount, null));
                        if (throttleEach) throttle();
                    } catch (Exception e) {
                        LOG.warn("Failed to collect K-line for {}", c, e);
                        failed.add(c);
                        if (eventBus != null)
                            eventBus.publishEvent(new NotifyEvent.DataCollectFailed(
                                "采集 " + c + " 失败: " + e.getMessage()));
                    } finally {
                        sem.release();
                    }
                }, executor));
            }
            for (var f : futures) f.join();
        }
        int total = 0;
        for (var e : results.entrySet()) total += e.getValue();
        // 失败重试轮：串行 + 限速，避免高并发再次触发限流
        int recovered = 0;
        if (!failed.isEmpty()) {
            for (String c : failed) {
                try {
                    int n = collectIncremental(c, maxBars > 0 ? maxBars : 300, profile, skipAdapters, onlyAdapters);
                    if (n > 0) { total += n; recovered++; }
                } catch (Exception e) {
                    LOG.warn("Retry failed for K-line {}", c, e);
                }
                if (throttleEach) throttle();
            }
            LOG.info("Full market collect retry: {} of {} failed stocks recovered", recovered, failed.size());
        }
        // 重试成功的从 failed 挪到 succeeded，保证计数口径一致。
        int succeeded = results.size() + recovered;
        int failedCount = Math.max(0, failed.size() - recovered);
        return new CollectResult(total, succeeded, failedCount, 0, totalCount);
    }

    /**
     * Iterate codes, skip if latest bar is fresh enough, collect otherwise.
     */
    private CollectResult collectIfStale(Iterable<String> codes, int maxAgeDays,
                                         SourceRouteProfile profile, Set<String> skipAdapters,
                                         Set<String> onlyAdapters) {
        LocalDate cutoff = MarketTime.today().minusDays(maxAgeDays);
        var codeList = toList(codes);   // 物化一次，避免双重迭代计数
        int total = 0, i = 0, skipped = 0, succeeded = 0, failedCount = 0, count = codeList.size();
        for (String code : codeList) {
            try {
                var latest = repo.latestDate(code, Market.detect(code), KlinePeriod.DAILY);
                if (latest.isPresent() && latest.get().isAfter(cutoff)) {
                    skipped++;
                    i++;
                    throttle();
                    continue;
                }
                int n = collectIncremental(code, 300, profile, skipAdapters, onlyAdapters);
                total += n;
                if (n > 0) succeeded++; else failedCount++;
                i++;
                if (eventBus != null)
                    eventBus.publishEvent(new NotifyEvent.DataCollectProgress(code, i, count, null));
                throttle();
            } catch (Exception e) {
                failedCount++;
                LOG.warn("Failed to collect K-line for {}", code, e);
                if (eventBus != null)
                    eventBus.publishEvent(new NotifyEvent.DataCollectFailed(
                        "采集 " + code + " 失败: " + e.getMessage()));
            }
        }
        LOG.info("Stale collect: {} fresh/skipped, {} ok / {} failed, {} bars from {} stocks",
            skipped, succeeded, failedCount, total, count);
        return new CollectResult(total, succeeded, failedCount, skipped, count);
    }

    /** Throttle between stock requests to avoid overwhelming data sources. */
    private static void throttle() {
        try { TimeUnit.MILLISECONDS.sleep(COLLECT_THROTTLE_MS); } catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
    }

    /** 物化 Iterable 为 List（采集流程需先计数再遍历，避免对同一个 Iterable 双重迭代）。 */
    private static List<String> toList(Iterable<String> codes) {
        var list = new ArrayList<String>();
        codes.forEach(list::add);
        return list;
    }

    /**
     * Fetch and store K-line for a single stock via {@link MarketDataFeed} failover chain.
     */
    int collectIncremental(String code, int maxBars) throws IOException {
        return collectIncremental(code, maxBars, SourceRouteProfile.QUALITY, Set.of());
    }

    /** 单只票的增量采集（可指定取源策略）。 */
    int collectIncremental(String code, int maxBars, SourceRouteProfile profile) throws IOException {
        return collectIncremental(code, maxBars, profile, Set.of());
    }

    /** 单只票的增量采集（可指定取源策略与排除的适配器，刷新时排除本地缓存源）。 */
    int collectIncremental(String code, int maxBars, SourceRouteProfile profile,
                           Set<String> skipAdapters) throws IOException {
        return collectIncremental(code, maxBars, profile, skipAdapters, Set.of());
    }

    /** 单只票的增量采集（可指定取源策略、排除集与允许集；允许集非空时只走这些源）。 */
    int collectIncremental(String code, int maxBars, SourceRouteProfile profile,
                           Set<String> skipAdapters, Set<String> onlyAdapters) throws IOException {
        Market market = Market.detect(code);
        var item = dataFeed.collect(DataTopic.KLINE_DAILY, code, market, null,
            skipAdapters, onlyAdapters, profile);
        return (item != null && item.content() != null && !item.content().isEmpty()) ? 1 : 0;
    }

    /** Collect K-line for a single stock. */
    public int collectOne(String code) throws IOException {
        return collectOne(code, SourceRouteProfile.QUALITY, Set.of());
    }

    /** Collect K-line for a single stock with an explicit routing profile. */
    public int collectOne(String code, SourceRouteProfile profile) throws IOException {
        return collectOne(code, profile, Set.of());
    }

    /** Collect K-line for a single stock, excluding local-cache adapters when refreshing. */
    public int collectOne(String code, SourceRouteProfile profile, Set<String> skipAdapters)
            throws IOException {
        return collectOne(code, profile, skipAdapters, Set.of());
    }

    /** Collect K-line for a single stock with an explicit allow-list (forced source). */
    public int collectOne(String code, SourceRouteProfile profile, Set<String> skipAdapters,
                          Set<String> onlyAdapters) throws IOException {
        return collectIncremental(code, 300, profile, skipAdapters, onlyAdapters);
    }

    /**
     * 采集市场上下文指数日线 → kline index 子目录（增量 45 日窗口，upsert 幂等）。
     *
     * <p>历史缺陷：{@link KlineStore#upsertIndex} 此前全库零调用方——index/*.bin
     * 停更于一次性手动回填（2026-08-11），REL_MOMENTUM/bullRelax 静默消费陈旧
     * 基准数据。本方法接入每日 collect 调度链后闭环。
     *
     * @return 成功更新的指数个数
     */
    public int collectIndexes() {
        return collectIndexes(MarketTime.today().minusDays(45));
    }

    public int collectIndexes(LocalDate since) {
        if (fqClient == null) {
            LOG.warn("[index] TencentFqKLineClient 未注入，跳过指数采集");
            return 0;
        }
        int ok = 0;
        for (var e : INDEX_SYMBOLS.entrySet()) {
            try {
                var bars = fqClient.fetchIndexDaily(e.getKey(), since, MarketTime.today());
                if (!bars.isEmpty()) {
                    if (ingestor != null) {
                        ingestor.ingestIndex(TencentFqKLineAdapter.rawDescriptor(),
                            e.getValue(), Market.CN, KlinePeriod.DAILY, bars,
                            "tencent-index", java.time.Instant.now(), null);
                    } else {
                        LOG.warn("[index] MarketBarIngestor 未注入，跳过 {} 写库", e.getValue());
                    }
                    ok++;
                } else {
                    LOG.warn("[index] {} 返回空", e.getValue());
                }
                Thread.sleep(COLLECT_THROTTLE_MS);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                break;
            } catch (Exception ex) {
                LOG.warn("[index] {} 采集失败: {}", e.getValue(), ex.getMessage());
            }
        }
        return ok;
    }

    public void watch(String accountId, String code) {
        watchlistStore.update(accountId, Market.CN, set -> {
            var next = new java.util.LinkedHashSet<>(set);
            next.add(code);
            return next;
        });
    }

    public Set<String> watchlist(String accountId) { return watchlistStore.load(accountId, Market.CN); }

    // ── MarketDataRefreshPort adapter ─────────────────────────────────
    @Override
    public int refreshOne(String code, SourceRouteProfile profile, Set<String> skipAdapters) throws Exception {
        return collectOne(code, profile, skipAdapters);
    }

    @Override
    public int refreshOne(String code, SourceRouteProfile profile, Set<String> skipAdapters,
                          Set<String> onlyAdapters) throws Exception {
        return collectOne(code, profile, skipAdapters, onlyAdapters);
    }

    @Override
    public com.jujin.agent.market.source.MarketDataRefreshPort.Result refreshAll(
            SourceRouteProfile profile, Set<String> skipAdapters) {
        return toPort(collectAllResult(profile, skipAdapters));
    }

    @Override
    public com.jujin.agent.market.source.MarketDataRefreshPort.Result refreshAll(
            SourceRouteProfile profile, Set<String> skipAdapters, Set<String> onlyAdapters) {
        return toPort(collectAllResult(profile, skipAdapters, onlyAdapters));
    }

    @Override
    public com.jujin.agent.market.source.MarketDataRefreshPort.Result refreshAllIfStale(
            int maxAgeDays, SourceRouteProfile profile, Set<String> skipAdapters) {
        return toPort(collectAllIfStaleResult(maxAgeDays, profile, skipAdapters));
    }

    @Override
    public com.jujin.agent.market.source.MarketDataRefreshPort.Result refreshAllIfStale(
            int maxAgeDays, SourceRouteProfile profile, Set<String> skipAdapters, Set<String> onlyAdapters) {
        return toPort(collectAllIfStaleResult(maxAgeDays, profile, skipAdapters, onlyAdapters));
    }

    private static com.jujin.agent.market.source.MarketDataRefreshPort.Result toPort(CollectResult r) {
        return new com.jujin.agent.market.source.MarketDataRefreshPort.Result(
            r.bars(), r.succeeded(), r.failed(), r.skipped(), r.total());
    }

}
