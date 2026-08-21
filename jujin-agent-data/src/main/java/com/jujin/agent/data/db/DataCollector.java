package com.jujin.agent.data.db;

import com.jujin.agent.data.DiagnosticContext;
import com.jujin.agent.data.MetricEvent;
import com.jujin.agent.data.AgentEvent;
import com.jujin.agent.data.DataFeed;
import com.jujin.agent.data.StockIdentity;
import com.jujin.agent.data.StockInfoIndex;
import com.jujin.agent.data.model.DataTopic;
import com.jujin.freeway.ioc.EventBus;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.jujin.agent.data.Market;
import com.jujin.agent.data.WatchlistStore;

import java.io.IOException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * Periodically collects K-line data via {@link DataFeed} (multi-source failover).
 *
 * <p>Three tiers of collection:
 * <ul>
 *   <li><b>Watchlist</b> — user's watched stocks only, small set ({@link #collectWatchlist},
 *       {@link #collectWatchlistIfStale})</li>
 *   <li><b>Full market</b> — all ~5500 CN stocks ({@link #collectAll},
 *       {@link #collectAllIfStale})</li>
 * </ul>
 */
public final class DataCollector {

    private static final Logger LOG = LoggerFactory.getLogger(DataCollector.class);

    /** Throttle delay (ms) between individual stock collections to avoid rate-limiting. */
    private static final long COLLECT_THROTTLE_MS = 200;

    /** 全市场采集并行度（虚拟线程路数，需与数据源限速平衡）。 */
    private static final int COLLECT_PARALLELISM = 8;

    private final DataFeed dataFeed;
    private final KlineStore repo;
    private final WatchlistStore watchlistStore;
    private final StockInfoIndex stockInfoIndex;
    private final EventBus eventBus;

    @com.jujin.freeway.ioc.annotation.Inject
    public DataCollector(DataFeed dataFeed, KlineStore repo,
                         WatchlistStore watchlistStore, StockInfoIndex stockInfoIndex) {
        this(dataFeed, repo, watchlistStore, stockInfoIndex, null);
    }

    public DataCollector(DataFeed dataFeed, KlineStore repo,
                         WatchlistStore watchlistStore, StockInfoIndex stockInfoIndex,
                         EventBus eventBus) {
        this.dataFeed = Objects.requireNonNull(dataFeed, "dataFeed");
        this.repo = Objects.requireNonNull(repo, "repo");
        this.watchlistStore = Objects.requireNonNull(watchlistStore, "watchlistStore");
        this.stockInfoIndex = Objects.requireNonNull(stockInfoIndex, "stockInfoIndex");
        this.eventBus = eventBus;
    }

    // ── Watchlist tier ──────────────────────────────────────────────────────

    /** Collect K-line for all watched stocks (no staleness check). */
    public int collectWatchlist() {
        DiagnosticContext.put("task", "data-collection-watchlist");
        try {
            long startTime = System.currentTimeMillis();
            Set<String> stocks = watchlist();
            if (eventBus != null) eventBus.publish(new AgentEvent.DataCollectStarted(stocks.size()));
            int total = collectAllCodes(stocks, false, 0);
            long durationMs = System.currentTimeMillis() - startTime;
            LOG.info("Watchlist collect: {} bars from {} stocks in {}ms", total, stocks.size(), durationMs);
            if (eventBus != null) {
                eventBus.publish(new AgentEvent.DataCollectDone(total, stocks.size()));
                eventBus.publish(new MetricEvent.DataCollectionComplete(stocks.size(), durationMs));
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
    public int collectWatchlistIfStale(int maxAgeDays) {
        DiagnosticContext.put("task", "data-collection-watchlist-stale");
        try {
            long startTime = System.currentTimeMillis();
            Set<String> stocks = watchlist();
            int total = collectIfStale(stocks, maxAgeDays);
            long durationMs = System.currentTimeMillis() - startTime;
            LOG.info("Watchlist stale collect: {} bars from {} stocks in {}ms", total, stocks.size(), durationMs);
            if (eventBus != null) {
                eventBus.publish(new AgentEvent.DataCollectDone(total, stocks.size()));
                eventBus.publish(new MetricEvent.DataCollectionComplete(stocks.size(), durationMs));
            }
            return total;
        } finally {
            DiagnosticContext.remove("task");
        }
    }

    // ── Full market tier ────────────────────────────────────────────────────

    /** Collect K-line for all ~5500 CN stocks (no staleness check). Heavy! */
    public int collectAll() {
        DiagnosticContext.put("task", "data-collection-all");
        try {
            long startTime = System.currentTimeMillis();
            List<String> codes = allMarketCodes();
            int total = collectAllCodes(codes, true, 0);
            long durationMs = System.currentTimeMillis() - startTime;
            LOG.info("Full market collect: {} bars from {} stocks in {}ms", total, codes.size(), durationMs);
            if (eventBus != null) {
                eventBus.publish(new AgentEvent.DataCollectDone(total, codes.size()));
                eventBus.publish(new MetricEvent.DataCollectionComplete(codes.size(), durationMs));
            }
            return total;
        } finally {
            DiagnosticContext.remove("task");
        }
    }

    /**
     * Collect K-line for CN stocks whose latest stored bar is older than
     * {@code maxAgeDays}. Heavy but incremental.
     */
    public int collectAllIfStale(int maxAgeDays) {
        DiagnosticContext.put("task", "data-collection-all-stale");
        try {
            long startTime = System.currentTimeMillis();
            List<String> codes = allMarketCodes();
            int total = collectIfStale(codes, maxAgeDays);
            long durationMs = System.currentTimeMillis() - startTime;
            LOG.info("Full market stale collect: {} bars from {} stocks in {}ms", total, codes.size(), durationMs);
            if (eventBus != null) {
                eventBus.publish(new AgentEvent.DataCollectDone(total, codes.size()));
                eventBus.publish(new MetricEvent.DataCollectionComplete(codes.size(), durationMs));
            }
            return total;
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
                    int n = collectIncremental(code, 300);
                    total += n;
                    throttle();
                } catch (Exception e) {
                    LOG.warn("Failed to recollect drifted {}: {}", code, e.getMessage());
                }
            }
            LOG.info("Drifted collect: {} bars from {} stocks", total, stale.size());
            if (eventBus != null)
                eventBus.publish(new AgentEvent.DataCollectDone(total, stale.size()));
            return total;
        } finally {
            DiagnosticContext.remove("task");
        }
    }

    /** Collect every code in the iterable, no staleness check. 虚拟线程并行（8 路），保留逐只限速。 */
    private int collectAllCodes(Iterable<String> codes, boolean throttleEach, int maxBars) {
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
                        int n = collectIncremental(c, maxBars > 0 ? maxBars : 300);
                        if (n > 0) results.put(c, n);
                        else failed.add(c);
                        int i = counter.incrementAndGet();
                        if (eventBus != null)
                            eventBus.publish(new AgentEvent.DataCollectProgress(c, i, totalCount, null));
                        if (throttleEach) throttle();
                    } catch (Exception e) {
                        LOG.warn("Failed to collect K-line for {}", c, e);
                        failed.add(c);
                        if (eventBus != null)
                            eventBus.publish(new AgentEvent.DataCollectFailed(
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
        if (!failed.isEmpty()) {
            int retried = 0;
            for (String c : failed) {
                try {
                    int n = collectIncremental(c, maxBars > 0 ? maxBars : 300);
                    if (n > 0) { total += n; retried++; }
                } catch (Exception e) {
                    LOG.warn("Retry failed for K-line {}", c, e);
                }
                if (throttleEach) throttle();
            }
            LOG.info("Full market collect retry: {} of {} failed stocks recovered", retried, failed.size());
        }
        return total;
    }

    /**
     * Iterate codes, skip if latest bar is fresh enough, collect otherwise.
     */
    private int collectIfStale(Iterable<String> codes, int maxAgeDays) {
        LocalDate cutoff = LocalDate.now().minusDays(maxAgeDays);
        var codeList = toList(codes);   // 物化一次，避免双重迭代计数
        int total = 0, i = 0, skipped = 0, count = codeList.size();
        for (String code : codeList) {
            try {
                var latest = repo.latestDate(StockIdentity.of(code, Market.detect(code)));
                if (latest.isPresent() && latest.get().isAfter(cutoff)) {
                    skipped++;
                    i++;
                    throttle();
                    continue;
                }
                int n = collectIncremental(code, 300);
                total += n;
                i++;
                if (eventBus != null)
                    eventBus.publish(new AgentEvent.DataCollectProgress(code, i, count, null));
                throttle();
            } catch (Exception e) {
                LOG.warn("Failed to collect K-line for {}", code, e);
                if (eventBus != null)
                    eventBus.publish(new AgentEvent.DataCollectFailed(
                        "采集 " + code + " 失败: " + e.getMessage()));
            }
        }
        LOG.info("Stale collect: {} fresh/skipped, {} bars from {} stocks", skipped, total, count);
        return total;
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
     * Fetch and store K-line for a single stock via {@link DataFeed} failover chain.
     */
    int collectIncremental(String code, int maxBars) throws IOException {
        Market market = Market.detect(code);
        var item = dataFeed.collect(DataTopic.KLINE_DAILY, code, market);
        return (item != null && item.content() != null && !item.content().isEmpty()) ? 1 : 0;
    }

    /** Collect K-line for a single stock. */
    public int collectOne(String code) throws IOException {
        return collectIncremental(code, 300);
    }

    public void watch(String code) {
        Set<String> current = new java.util.HashSet<>(watchlist());
        if (current.add(code)) watchlistStore.save(Market.CN, current);
    }

    public Set<String> watchlist() { return watchlistStore.load(Market.CN); }
}
