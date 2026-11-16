package com.jujin.agent.market.collect;

import com.jujin.agent.storage.db.AdjustmentDriftDetector;
import com.jujin.agent.storage.db.KlineStore;

import com.jujin.agent.market.event.DiagnosticContext;
import com.jujin.agent.market.event.MetricEvent;
import com.jujin.agent.market.event.NotifyEvent;
import com.jujin.agent.market.service.DataFeed;
import com.jujin.agent.storage.StockIdentity;
import com.jujin.agent.market.index.StockInfoIndex;
import com.jujin.agent.storage.model.DataTopic;
import com.jujin.freeway.ioc.event.EventBus;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.jujin.agent.storage.Market;
import com.jujin.agent.account.WatchlistPort;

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

    private final DataFeed dataFeed;
    private final KlineStore repo;
    private final WatchlistPort watchlistStore;
    private final StockInfoIndex stockInfoIndex;
    private final EventBus eventBus;
    private final com.jujin.agent.market.client.TencentFqKLineClient fqClient;

    /** 市场上下文指数（腾讯完整符号 → 本地存储代码）。 */
    private static final java.util.LinkedHashMap<String, String> INDEX_SYMBOLS = new java.util.LinkedHashMap<>();
    static {
        INDEX_SYMBOLS.put("sh000905", "000905"); // 中证500 — REL_MOMENTUM / bullRelax 基准
        INDEX_SYMBOLS.put("sh000300", "000300"); // 沪深300
        INDEX_SYMBOLS.put("sh000016", "000016"); // 上证50
        INDEX_SYMBOLS.put("sh000906", "000906"); // 中证800
        INDEX_SYMBOLS.put("sz399001", "399001"); // 深证成指
        INDEX_SYMBOLS.put("sz399006", "399006"); // 创业板指
    }

    @com.jujin.freeway.ioc.annotation.Inject
    public DataCollector(DataFeed dataFeed, KlineStore repo,
                         WatchlistPort watchlistStore, StockInfoIndex stockInfoIndex,
                         EventBus eventBus,
                         com.jujin.agent.market.client.TencentFqKLineClient fqClient) {
        this.dataFeed = java.util.Objects.requireNonNull(dataFeed, "dataFeed");
        this.repo = java.util.Objects.requireNonNull(repo, "repo");
        this.watchlistStore = java.util.Objects.requireNonNull(watchlistStore, "watchlistStore");
        this.stockInfoIndex = java.util.Objects.requireNonNull(stockInfoIndex, "stockInfoIndex");
        // 旧 @Inject 形态给 eventBus 传 null — 容器路径上采集进度/完成事件
        // 从未发过（SSE 进度、MetricsCollector 全潜伏）。
        this.eventBus = eventBus;
        this.fqClient = fqClient;
    }

    // ── Watchlist tier ──────────────────────────────────────────────────────

    /** Collect K-line for all watched stocks (no staleness check). */
    public int collectWatchlist(String accountId) {
        DiagnosticContext.put("task", "data-collection-watchlist");
        try {
            long startTime = System.currentTimeMillis();
            Set<String> stocks = watchlist(accountId);
            if (eventBus != null) eventBus.publishEvent(new NotifyEvent.DataCollectStarted(stocks.size()));
            int total = collectAllCodes(stocks, false, 0);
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
            int total = collectIfStale(stocks, maxAgeDays);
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
        DiagnosticContext.put("task", "data-collection-all");
        try {
            long startTime = System.currentTimeMillis();
            List<String> codes = allMarketCodes();
            int total = collectAllCodes(codes, true, 0);
            long durationMs = System.currentTimeMillis() - startTime;
            LOG.info("Full market collect: {} bars from {} stocks in {}ms", total, codes.size(), durationMs);
            if (eventBus != null) {
                eventBus.publishEvent(new NotifyEvent.DataCollectDone(total, codes.size()));
                eventBus.publishEvent(new MetricEvent.DataCollectionComplete(codes.size(), durationMs));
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
                eventBus.publishEvent(new NotifyEvent.DataCollectDone(total, codes.size()));
                eventBus.publishEvent(new MetricEvent.DataCollectionComplete(codes.size(), durationMs));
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
                eventBus.publishEvent(new NotifyEvent.DataCollectDone(total, stale.size()));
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
                    eventBus.publishEvent(new NotifyEvent.DataCollectProgress(code, i, count, null));
                throttle();
            } catch (Exception e) {
                LOG.warn("Failed to collect K-line for {}", code, e);
                if (eventBus != null)
                    eventBus.publishEvent(new NotifyEvent.DataCollectFailed(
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
        return collectIndexes(LocalDate.now().minusDays(45));
    }

    public int collectIndexes(LocalDate since) {
        if (fqClient == null) {
            LOG.warn("[index] TencentFqKLineClient 未注入，跳过指数采集");
            return 0;
        }
        int ok = 0;
        for (var e : INDEX_SYMBOLS.entrySet()) {
            try {
                var bars = fqClient.fetchIndexDaily(e.getKey(), since, LocalDate.now());
                if (!bars.isEmpty()) {
                    repo.upsertIndex(bars, e.getValue(), Market.CN, KlinePeriod.DAILY);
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
}
