package com.jujin.agent.local.market.collect;

import com.jujin.agent.storage.MarketTime;

import com.jujin.agent.market.collect.DataBackfillReadPorts;
import com.jujin.agent.storage.StockInfo;

import com.jujin.agent.local.storage.db.AdjFactorStore;
import com.jujin.agent.local.storage.db.AnnouncementsCache;
import com.jujin.agent.local.storage.db.ConsensusCache;
import com.jujin.agent.local.storage.db.FinDataStore;
import com.jujin.agent.local.storage.db.FundFlowCache;
import com.jujin.agent.local.storage.db.NewsCache;
import com.jujin.agent.storage.port.AnnouncementPort;
import com.jujin.agent.storage.port.ConsensusPort;
import com.jujin.agent.storage.port.FundamentalPort;
import com.jujin.agent.storage.port.FundFlowPort;
import com.jujin.agent.storage.port.NewsPort;
import com.jujin.agent.local.market.normalize.MarketBarIngestor;
import com.jujin.agent.local.market.adapter.TencentFqKLineAdapter;

import com.jujin.agent.storage.*;
import com.jujin.agent.storage.model.DataTopic;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.ioc.annotation.Inject;
import com.jujin.freeway.ioc.symbol.SymbolSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import com.jujin.agent.local.market.derive.AdjFactorRebuildService;
import com.jujin.agent.local.market.derive.PeriodRebuildService;
import com.jujin.agent.market.collect.ConsensusCollector;
import com.jujin.agent.market.source.MarketDataFeed;
import com.jujin.agent.local.market.collect.MarginCollector;
import com.jujin.agent.storage.Market;
import com.jujin.agent.local.market.index.StockInfoEnricher;
import com.jujin.agent.local.market.index.StockInfoIndex;
import com.jujin.agent.config.StoragePaths;
import com.jujin.agent.config.StoreFormat;
import com.jujin.agent.market.client.TencentFqKLineClient;
import com.jujin.agent.local.market.collect.ValuationCollector;
import com.jujin.agent.storage.model.KlinePeriod;
import com.jujin.agent.runtime.job.JobStore;
import com.jujin.agent.runtime.job.JobStoreSubmissionPort;
import com.jujin.agent.local.runtime.LocalHostProfile;

/**
 * 全量A股数据预采集引擎 — 把 5534 只股票的诊股前置信息拉到本地缓存。
 *
 * <p>与现有 MarketDataFeed/TopicDataResolver 体系互补：负责批量预填缓存，
 * 诊股时 TopicDataResolver 的 persistent cache 命中就不再走 live fetch。
 *
 * <h3>阶段</h3>
 * <ol>
 *   <li>{@code stock_info} — StockInfo 富化（行业/概念标签）</li>
 *   <li>{@code kline_daily} — K-line 日线（窗口化、可续跑）</li>
 *   <li>{@code periods} — 由本地 raw 日线派生周/月线</li>
 *   <li>{@code fundamentals} — 基本面数据</li>
 *   <li>{@code news} — 新闻数据</li>
 *   <li>{@code fundflow} — 资金流数据</li>
 *   <li>{@code announcements} — 公告数据</li>
 * </ol>
 */
public final class DataBackfillService {

    private static final Logger LOG = LoggerFactory.getLogger(DataBackfillService.class);

    private static final long API_DELAY_MS = 200;
    private static final int MAX_CONSECUTIVE_ERRORS = 10;
    private static final String DEFAULT_FLOOR = "2018-01-01";
    private static final int DEFAULT_WINDOW_DAYS = 730;

    private final StockInfoIndex stockInfoIndex;
    private final StockInfoEnricher stockInfoEnricher;
    private final MarketBarIngestor ingestor;
    private final TencentFqKLineClient tencentFqKLineClient;
    private final MarketDataFeed dataFeed;
    private final DataBackfillReadPorts readPorts;
    private final ConsensusCollector consensusCollector;
    private final MarginCollector marginCollector;
    private final AdjFactorRebuildService adjFactorRebuild;
    private final ValuationCollector valuationCollector;
    private final PeriodRebuildService periodRebuild;
    private final SymbolSource symbols;
    private final Path progressFile;

    private final AtomicBoolean running = new AtomicBoolean(false);
    private volatile boolean cancelled;
    private final JobStore jobs;
    private final JobStoreSubmissionPort submissions;
    private volatile String currentJobId;
    private volatile String nextJobId;
    /** If non-null, re-check all stocks for coverage back to this date. */
    private volatile LocalDate sinceDate;

    public DataBackfillService(
            Path homeDir,
            StockInfoIndex stockInfoIndex,
            StockInfoEnricher stockInfoEnricher,
            MarketBarIngestor ingestor,
            TencentFqKLineClient tencentFqKLineClient,
            MarketDataFeed dataFeed,
            NewsCache newsCache,
            FinDataStore finDataStore,
            FundFlowCache fundFlowCache,
            AnnouncementsCache announcementsCache,
            ConsensusCache consensusCache,
            ConsensusCollector consensusCollector,
            MarginCollector marginCollector,
            AdjFactorRebuildService adjFactorRebuild,
            ValuationCollector valuationCollector,
            PeriodRebuildService periodRebuild,
            SymbolSource symbols,
            JobStore jobs) {
        this(homeDir, stockInfoIndex, stockInfoEnricher, ingestor, tencentFqKLineClient,
            dataFeed, newsCache, finDataStore, fundFlowCache, announcementsCache,
            consensusCache, consensusCollector, marginCollector, adjFactorRebuild,
            valuationCollector, periodRebuild, symbols, jobs, JobStoreSubmissionPort.INLINE);
    }

    public DataBackfillService(
            @Inject("homeDir") Path homeDir,
            StockInfoIndex stockInfoIndex,
            StockInfoEnricher stockInfoEnricher,
            MarketBarIngestor ingestor,
            TencentFqKLineClient tencentFqKLineClient,
            MarketDataFeed dataFeed,
            NewsCache newsCache,
            FinDataStore finDataStore,
            FundFlowCache fundFlowCache,
            AnnouncementsCache announcementsCache,
            ConsensusCache consensusCache,
            ConsensusCollector consensusCollector,
            MarginCollector marginCollector,
            AdjFactorRebuildService adjFactorRebuild,
            ValuationCollector valuationCollector,
            PeriodRebuildService periodRebuild,
            SymbolSource symbols,
            JobStore jobs,
            JobStoreSubmissionPort submissions) {
        this(homeDir, stockInfoIndex, stockInfoEnricher, ingestor, tencentFqKLineClient,
            dataFeed, new DataBackfillReadPorts(newsCache, finDataStore, fundFlowCache,
                announcementsCache, consensusCache), consensusCollector, marginCollector,
            adjFactorRebuild, valuationCollector, periodRebuild, symbols, jobs, submissions);
    }

    @Inject
    public DataBackfillService(
            @Inject("homeDir") Path homeDir,
            StockInfoIndex stockInfoIndex,
            StockInfoEnricher stockInfoEnricher,
            MarketBarIngestor ingestor,
            TencentFqKLineClient tencentFqKLineClient,
            MarketDataFeed dataFeed,
            DataBackfillReadPorts readPorts,
            ConsensusCollector consensusCollector,
            MarginCollector marginCollector,
            AdjFactorRebuildService adjFactorRebuild,
            ValuationCollector valuationCollector,
            PeriodRebuildService periodRebuild,
            SymbolSource symbols,
            JobStore jobs,
            JobStoreSubmissionPort submissions) {
        this.stockInfoIndex = stockInfoIndex;
        this.stockInfoEnricher = stockInfoEnricher;
        this.ingestor = ingestor;
        this.tencentFqKLineClient = tencentFqKLineClient;
        this.dataFeed = dataFeed;
        this.readPorts = readPorts;
        this.consensusCollector = consensusCollector;
        this.marginCollector = marginCollector;
        this.adjFactorRebuild = adjFactorRebuild;
        this.valuationCollector = valuationCollector;
        this.periodRebuild = periodRebuild;
        this.symbols = symbols;
        this.jobs = jobs;
        this.submissions = submissions == null ? JobStoreSubmissionPort.INLINE : submissions;
        this.progressFile = homeDir.resolve(StoragePaths.RUNTIME_BACKFILL);
    }

    // ═══════════════════════════════════════════════════════════════
    // 公开 API
    // ═══════════════════════════════════════════════════════════════

    /**
     * 是否正在运行 —— 本副本在跑，或共享 job 状态里还有 RUNNING（其他副本在跑）。
     *
     * <p>不能因为“本副本没有本地线程”就取消共享 RUNNING：cloud 是多副本，
     * 单机也可能有管理端/后台任务。进程内异常退出路径由 runBackfill 写终态，
     * 进程重启残留由 RuntimeWiring 的 jobs sweep 标 INTERRUPTED。
     */
    public boolean isRunning() {
        return running.get() || (jobs != null && jobs.running("data-backfill").isPresent());
    }
    public void cancel() {
        cancelled = true;
        String jobId = currentJobId;
        if (jobs != null && jobId == null) {
            jobId = jobs.cancellable("data-backfill").map(JobStore.Job::id).orElse(null);
        }
        if (jobs != null && jobId != null) jobs.cancel(jobId, "已取消：用户主动停止");
    }

    /**
     * 本地启动后自动开跑：local 默认开，cloud 默认关（避免每个副本自跑）；
     * 用户主动取消/已完成时不自动重跑，paused/半途中断时续跑。
     */
    public void autoStartIfIdle() {
        String mode = cfg("data.backfill.auto", "auto");
        boolean local = LocalHostProfile.isLocal();
        boolean enabled = "auto".equalsIgnoreCase(mode) ? local : Boolean.parseBoolean(mode);
        if (!enabled || isRunning()) return;
        var p = loadProgress();
        if ("cancelled".equals(p.status)) return;
        // v2 已完成（有窗口计划）且最新窗口已覆盖今天才跳过；旧 v1 的 completed
        // 不代表窗口化回填已跑过，停机多日后也要补近端缺口。
        if ("completed".equals(p.status) && p.floorDate != null && !p.klineWindows.isEmpty()) {
            String end = p.klineWindows.get(0).end;
            if (end != null) {
                long gapDays = java.time.temporal.ChronoUnit.DAYS.between(
                    LocalDate.parse(end), MarketTime.today());
                // 小缺口交给每日 collect；只有明显停机才自动补窗口，避免每天全市场重扫。
                if (gapDays < gapDays()) return;
            }
        }
        try {
            start(Set.of("kline_daily", "periods", "adjfactor"), null, null, false);
        } catch (IllegalArgumentException e) {
            // 首启股票列表还没加载：自动回填不应当把启动线程打挂，等下一次
            // warmup/用户手动触发再试。
            LOG.warn("[backfill] 自动回填暂不可用：{}", e.getMessage());
        }
    }

    private LocalDate floorDate() {
        String v = cfg("data.backfill.floor-date", DEFAULT_FLOOR);
        try {
            return LocalDate.parse(v.trim());
        } catch (DateTimeParseException e) {
            LOG.warn("[backfill] 非法地板日期 {}，使用 {}", v, DEFAULT_FLOOR);
            return LocalDate.parse(DEFAULT_FLOOR);
        }
    }

    private int windowDays() {
        String v = cfg("data.backfill.window-days", String.valueOf(DEFAULT_WINDOW_DAYS));
        try {
            int n = Integer.parseInt(v.trim());
            return Math.max(30, Math.min(n, 3650));
        } catch (NumberFormatException e) {
            return DEFAULT_WINDOW_DAYS;
        }
    }

    private long gapDays() {
        String v = cfg("data.backfill.gap-days", "7");
        try {
            return Math.max(0, Long.parseLong(v.trim()));
        } catch (NumberFormatException e) {
            return 7;
        }
    }

    private int parallelism() {
        String v = cfg("data.backfill.parallelism", "4");
        try {
            return Math.max(1, Math.min(Integer.parseInt(v.trim()), 8));
        } catch (NumberFormatException e) {
            return 4;
        }
    }

    private long throttleMs() {
        String v = cfg("data.backfill.throttle-ms", String.valueOf(API_DELAY_MS));
        try {
            return Math.max(0, Math.min(Long.parseLong(v.trim()), 10_000L));
        } catch (NumberFormatException e) {
            return API_DELAY_MS;
        }
    }

    private String cfg(String key, String fallback) {
        if (symbols == null) return fallback;
        try {
            String v = symbols.resolve(key, fallback);
            return v == null || v.isBlank() ? fallback : v;
        } catch (RuntimeException e) {
            return fallback;
        }
    }

    /**
     * 启动回填。
     *
     * @param phases   要运行的阶段列表。null 或空表示全部。
     * @param codes    限定股票列表。null 或空表示全部 CN 股票。
     * @param sinceDate 如果非 null，检查数据覆盖范围是否回退至此日期，
     *                  已有足够数据则跳过。同时重置进度状态使阶段重新运行。
     */
    public BackfillProgress backfill(Set<String> phases, List<String> codes, LocalDate sinceDate) {
        return runSynchronous(phases, codes, sinceDate, false, false);
    }

    private BackfillProgress runSynchronous(Set<String> phases, List<String> codes,
                                            LocalDate sinceDate, boolean restart,
                                            boolean throwIfBusy) {
        if (!running.compareAndSet(false, true)) {
            if (throwIfBusy) throw new IllegalStateException("数据回填正在运行中");
            LOG.warn("Backfill already running");
            return loadProgress();
        }
        cancelled = false;
        this.sinceDate = sinceDate;
        currentJobId = takeJobId();
        try {
            prepare(phases, codes, restart);
            return runBackfill(phases, codes);
        } catch (RuntimeException e) {
            markFailed(e);
            throw e;
        } finally {
            this.sinceDate = null;
            running.set(false);
            currentJobId = null;
        }
    }

    private String takeJobId() {
        String id = nextJobId;
        nextJobId = null;
        return id != null ? id : "backfill-" + System.currentTimeMillis();
    }

    /**
     * 异步启动/续跑：立即返回当前进度，窗口回填在虚拟线程执行。
     *
     * <p>与同步 {@link #backfill} 共用同一份进度和 JobStore；HTTP 接口应使用本方法，
     * 否则请求线程会被几十分钟的全市场回填占住。
     */
    public BackfillProgress start(Set<String> phases, List<String> codes,
                                  LocalDate sinceDate, boolean restart) {
        if (isRunning()) return loadProgress();
        if (!running.compareAndSet(false, true)) return loadProgress();
        cancelled = false;
        this.sinceDate = sinceDate;
        currentJobId = takeJobId();
        BackfillProgress prepared;
        try {
            prepared = prepare(phases, codes, restart);
            saveProgress(prepared);
        } catch (RuntimeException e) {
            this.sinceDate = null;
            running.set(false);
            currentJobId = null;
            throw e;
        }
        Thread.ofVirtual().name("data-backfill").start(() -> {
            try {
                runBackfill(phases, codes);
            } catch (Throwable t) {
                LOG.error("[backfill] 任务异常终止", t);
                markFailed(t);
            } finally {
                this.sinceDate = null;
                running.set(false);
                currentJobId = null;
            }
        });
        return prepared;
    }

    /**
     * Cloud/调度入口：创建 durable data-backfill job；local 保留原 start 异步行为。
     */
    public BackfillProgress submit(String accountId, Set<String> phases, List<String> codes,
                                   LocalDate sinceDate, boolean restart) {
        if (isRunning()) return loadProgress();
        if (!submissions.durable()) {
            return start(phases, codes, sinceDate, restart);
        }

        String jobId = "backfill-" + System.currentTimeMillis();
        var initial = new BackfillProgress();
        initial.status = "running";
        initial.startedAt = Instant.now().toString();
        initial.updatedAt = initial.startedAt;
        var payload = new LinkedHashMap<String, String>();
        payload.put("phases", phases == null ? "" : String.join(",", phases));
        payload.put("codes", codes == null ? "" : String.join(",", codes));
        payload.put("sinceDate", sinceDate == null ? "" : sinceDate.toString());
        payload.put("restart", Boolean.toString(restart));
        var job = new JobStore.Job(jobId, "data-backfill", JobStore.RUNNING, 0, "queued",
            Map.of("progress", initial.toJson()), System.currentTimeMillis(), 0);
        submissions.submit(new JobStoreSubmissionPort.Submission(
            job, accountId == null ? "system" : accountId, payload));
        saveProgress(initial);
        return initial;
    }

    /** durable runner 执行 data-backfill job（当前 cloud runner 尚未注册该 handler）。 */
    public void executeQueued(String jobId, Set<String> phases, List<String> codes,
                              LocalDate sinceDate, boolean restart) {
        nextJobId = jobId;
        try {
            runSynchronous(phases, codes, sinceDate, restart, true);
        } catch (RuntimeException e) {
            markFailedIfActive(jobId, e.toString());
            throw e;
        } finally {
            nextJobId = null;
        }
    }

    /** Worker 达到重试上限时落共享失败终态。 */
    public void markFailedIfActive(String jobId, String reason) {
        if (jobs == null || jobId == null) return;
        var current = jobs.get(jobId).orElse(null);
        if (current != null && current.terminal()) return;
        var data = current == null ? Map.<String, Object>of() : current.data();
        jobs.save(new JobStore.Job(jobId, "data-backfill", JobStore.FAILED, 0,
            reason, data, System.currentTimeMillis(), 0));
    }

    /**
     * 启动前准备/恢复进度：生成或复用窗口计划，设置 running。
     * 窗口化 K 线只支持全市场；单只股票请走 {@code refresh_data}，避免覆盖全市场断点。
     */
    private BackfillProgress prepare(Set<String> phases, List<String> codes, boolean restart) {
        if ((codes == null || codes.isEmpty()) && allCodesFromIndex().isEmpty()) {
            throw new IllegalArgumentException(
                "股票列表尚未加载（行情索引为空），现在不能回填；请稍后重试或先检查数据源/网络");
        }
        Set<String> normalized = normalizePhases(phases);
        boolean kline = shouldRunKline(normalized);
        if (kline && codes != null && !codes.isEmpty()) {
            throw new IllegalArgumentException(
                "窗口化 K 线回填只支持全市场；单只股票请用 refresh_data(kind=quote, codes=...)");
        }
        String floor = floorDate().toString();
        int days = windowDays();
        var p = restart ? new BackfillProgress() : loadProgress();
        boolean reset = restart || !floor.equals(p.floorDate) || p.windowDays != days;
        p.floorDate = floor;
        p.windowDays = days;
        if (kline && (reset || p.klineWindows.isEmpty())) {
            p.klineWindows = generateWindows(LocalDate.parse(floor), MarketTime.today(), days);
        } else if (kline && !p.klineWindows.isEmpty()) {
            appendNewestGap(p, days, MarketTime.today());
        }
        // 显式请求的阶段先落成 pending：启动响应/percent 才能看出"还有活要干"，
        // 不会用上一次已完成阶段的 100% 冒充本轮进度；已完成阶段重新请求则重跑。
        if (normalized != null) {
            for (String name : normalized) {
                var ph = p.phases.computeIfAbsent(name, k -> new PhaseProgress());
                if ("done".equals(ph.status) || "stopped".equals(ph.status)) {
                    ph.status = "pending";
                    ph.completed = 0;
                    ph.errors.clear();
                }
            }
        }
        p.status = "running";
        if (p.startedAt == null) p.startedAt = Instant.now().toString();
        p.completedAt = null;
        p.updatedAt = Instant.now().toString();
        return p;
    }

    /**
     * 已完成的最新窗口之后又过了几天：补一个（或几个）近端窗口，而不是重扫全部历史。
     * 只在最新窗口已完成时追加，避免抢在未完成的窗口前面改变顺序。
     */
    private static void appendNewestGap(BackfillProgress p, int windowDays, LocalDate today) {
        if (p.klineWindows.isEmpty()) return;
        var newest = p.klineWindows.get(0);
        if (!"done".equals(newest.status) || newest.end == null) return;
        LocalDate end = LocalDate.parse(newest.end);
        if (!end.isBefore(today)) return;
        var gap = new ArrayList<KlineWindowProgress>();
        for (var w : KlineWindowPlan.plan(end.plusDays(1), today, windowDays)) {
            var n = new KlineWindowProgress();
            n.start = w.start().toString();
            n.end = w.end().toString();
            n.status = "pending";
            gap.add(n);
        }
        p.klineWindows.addAll(0, gap);
    }

    private void markFailed(Throwable e) {
        try {
            var last = loadProgress();
            last.status = "failed";
            last.updatedAt = Instant.now().toString();
            saveProgress(last);
            if (jobs != null && currentJobId != null) {
                String why = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
                jobs.save(new JobStore.Job(currentJobId, "data-backfill", JobStore.FAILED, 0,
                    why, Map.of("progress", last.toJson()), System.currentTimeMillis(), 0));
            }
        } catch (RuntimeException ignored) {
            // 失败标记不能再把原始异常盖掉
        }
    }

    private static Set<String> normalizePhases(Set<String> phases) {
        if (phases == null || phases.isEmpty()) return null;
        var out = new LinkedHashSet<String>();
        for (String p : phases) {
            if (p == null || p.isBlank()) continue;
            String v = p.trim();
            if ("kline_weekly".equals(v) || "kline_monthly".equals(v)) v = "periods";
            out.add(v);
        }
        return out.isEmpty() ? null : out;
    }

    private static boolean shouldRunKline(Set<String> phases) {
        return phases == null || phases.contains("kline_daily");
    }

    private static List<KlineWindowProgress> generateWindows(LocalDate floor, LocalDate today,
                                                             int windowDays) {
        var out = new ArrayList<KlineWindowProgress>();
        for (var w : KlineWindowPlan.plan(floor, today, windowDays)) {
            var p = new KlineWindowProgress();
            p.start = w.start().toString();
            p.end = w.end().toString();
            p.status = "pending";
            out.add(p);
        }
        return out;
    }

    /**
     * 读取当前进度（不启动采集）。
     *
     * <p>本机进度文件与共享 job 状态可能各自更新：本副本在跑时文件最新；
     * 提交在别处时文件是旧的（或不存在）。按时间戳取较新的一份，避免
     * "查询落到没有该任务的副本"看到上次运行的旧进度。
     */
    public BackfillProgress loadProgress() {
        BackfillProgress local = null;
        long localAt = -1;
        if (Files.exists(progressFile)) {
            try {
                local = BackfillProgress.fromJson(JsonUtils.parseObject(Files.readString(progressFile)));
                localAt = Files.getLastModifiedTime(progressFile).toMillis();
            } catch (Exception e) {
                LOG.warn("Failed to load backfill progress: {}", e.getMessage());
            }
        }
        var job = jobs == null ? null : jobs.latest("data-backfill").orElse(null);
        var shared = job == null ? null : jobProgress(job);
        if (shared != null && (local == null || job.updatedAt() > localAt)) return shared;
        return local == null ? new BackfillProgress() : local;
    }

    @SuppressWarnings("unchecked")
    private static BackfillProgress jobProgress(JobStore.Job job) {
        if (!(job.data().get("progress") instanceof Map<?, ?> m)) return null;
        try {
            return BackfillProgress.fromJson(JsonUtils.parseObject(
                JsonUtils.toJson((Map<String, Object>) m)));
        } catch (RuntimeException e) {
            return null;
        }
    }

    // ═══════════════════════════════════════════════════════════════
    // 内部 — 执行引擎
    // ═══════════════════════════════════════════════════════════════

    private BackfillProgress runBackfill(Set<String> phases, List<String> codes) {
        var allCodes = (codes != null && !codes.isEmpty())
            ? codes
            : allCodesFromIndex();

        if (allCodes.isEmpty()) {
            // prepare 已经写过 RUNNING；这里必须写终态并释放共享 Job，
            // 否则 isRunning() 会一直为真，下一次回填永远启动不了。
            String why = "股票列表尚未加载（行情索引为空），本次回填未开始";
            LOG.warn("[backfill] {}", why);
            markFailed(new IllegalStateException(why));
            return loadProgress();
        }

        Set<String> wanted = normalizePhases(phases);
        LOG.info("Backfill started for {} stocks, phases: {}",
            allCodes.size(), wanted != null ? wanted : "all");

        var progress = loadProgress();
        progress.status = "running";
        if (progress.startedAt == null) progress.startedAt = Instant.now().toString();
        progress.updatedAt = Instant.now().toString();

        runPhaseIfRequested(wanted, progress, "stock_info", allCodes, this::backfillStockInfo, "行业/概念富化");
        if (shouldRunKline(wanted)) {
            runKlineWindows(progress, allCodes);
            if ("paused".equals(progress.status) || "cancelled".equals(progress.status)) {
                saveProgress(progress);
                return progress;
            }
        }
        runPhaseIfRequested(wanted, progress, "periods", allCodes, this::backfillPeriods, "周/月线派生");
        runPhaseIfRequested(wanted, progress, "fundamentals", allCodes, this::backfillFundamentals, "基本面");
        runPhaseIfRequested(wanted, progress, "news", allCodes, this::backfillNews, "新闻");
        runPhaseIfRequested(wanted, progress, "consensus", allCodes, this::backfillConsensus, "一致预期");
        runPhaseIfRequested(wanted, progress, "fundflow", allCodes, this::backfillFundFlow, "资金流");
        runPhaseIfRequested(wanted, progress, "announcements", allCodes, this::backfillAnnouncements, "公告");
        runPhaseIfRequested(wanted, progress, "margin", allCodes, this::backfillMargin, "融资融券");
        runPhaseIfRequested(wanted, progress, "adjfactor", allCodes, this::backfillAdjFactor, "复权因子重推");
        runPhaseIfRequested(wanted, progress, "valuation", allCodes, this::backfillValuation, "估值历史");

        progress.status = cancelled ? "cancelled" : "completed";
        progress.completedAt = Instant.now().toString();
        progress.updatedAt = Instant.now().toString();
        saveProgress(progress);
        LOG.info("Backfill completed. {} phases done.", progress.phases.size());
        return progress;
    }

    /**
     * 回填写库 sink —— 唯一入口是 {@link MarketBarIngestor}（RAW/LOTS/YUAN → 手/万元），
     * 不允许在这里直接 KlineStore.upsert（V101 后会把元金额写进万元库）。
     */
    KlineWindowBackfill.Sink klineSink() {
        return (code, bars) -> ingestor.ingest(TencentFqKLineAdapter.rawDescriptor(),
            code, Market.CN, KlinePeriod.DAILY, bars, "tencent-fq", Instant.now(), null);
    }

    /** 窗口外层、代码内层；进度由 KlineWindowBackfill 在代码级断点维护。 */
    private void runKlineWindows(BackfillProgress progress, List<String> allCodes) {
        var phase = progress.phases.computeIfAbsent("kline_daily", k -> new PhaseProgress());
        phase.status = "running";
        for (var w : progress.klineWindows) w.total = allCodes.size();
        updateKlineAggregate(progress, phase);
        saveProgress(progress);

        long throttle = throttleMs();
        for (int wi = 0; wi < progress.klineWindows.size(); wi++) {
            var wp = progress.klineWindows.get(wi);
            if (wp.done()) continue;
            if (isCancelledNow()) {
                wp.status = "cancelled";
                phase.status = "cancelled";
                progress.status = "cancelled";
                saveProgress(progress);
                return;
            }
            var fetcher = (KlineWindowBackfill.Fetcher) (code, start, end) ->
                tencentFqKLineClient.fetchRawStrict(code, Market.CN, start, end);
            var sink = klineSink();
            var control = new KlineWindowBackfill.Control() {
                @Override public boolean cancelled() { return isCancelledNow(); }
                @Override public void save(boolean force) {
                    updateKlineAggregate(progress, phase);
                    saveProgress(progress);
                }
            };

            var outcome = KlineWindowBackfill.run(allCodes, wp, fetcher, sink, control,
                throttle, parallelism());
            updateKlineAggregate(progress, phase);
            if (outcome == KlineWindowBackfill.Outcome.PAUSED) {
                phase.status = "paused";
                progress.status = "paused";
                saveProgress(progress);
                return;
            }
            if (outcome == KlineWindowBackfill.Outcome.CANCELLED) {
                phase.status = "cancelled";
                progress.status = "cancelled";
                saveProgress(progress);
                return;
            }
            saveProgress(progress);
        }
        phase.status = "done";
        updateKlineAggregate(progress, phase);
        saveProgress(progress);
    }

    private void updateKlineAggregate(BackfillProgress progress, PhaseProgress phase) {
        int total = 0, completed = 0;
        for (var w : progress.klineWindows) {
            total += w.total;
            completed += w.completed;
        }
        phase.total = total;
        phase.completed = completed;
    }

    private boolean isCancelledNow() {
        return cancelled || (jobs != null && currentJobId != null
            && jobs.isCancelled(currentJobId));
    }

    /** 周/月线从本地 raw 日线派生，不再走网络。 */
    private void backfillPeriods(String code) {
        if (periodRebuild == null) return;
        periodRebuild.rebuildOne(code, floorDate(), MarketTime.today());
    }

    private List<String> allCodesFromIndex() {
        if (stockInfoIndex == null) return List.of();
        stockInfoIndex.ensureLoaded();
        return stockInfoIndex.allCnCodes();
    }

    private void runPhaseIfRequested(Set<String> phases, BackfillProgress progress,
                                     String phaseName, List<String> allCodes,
                                     PhaseRunner runner, String label) {
        if (cancelled) return;
        if (phases != null && !phases.isEmpty() && !phases.contains(phaseName)) return;

        var phase = progress.phases.computeIfAbsent(phaseName, k -> new PhaseProgress());
        // 总是更新 total 为当前宇宙大小，避免因进度文件残留旧 total 导致显示偏差
        phase.total = allCodes.size();

        if (sinceDate != null) {
            // 重置已完成阶段，让 runner 用 sinceDate 检查每只股的覆盖范围
            if (!"pending".equals(phase.status)) {
                phase.status = "pending";
                phase.completed = 0;
                phase.errors.clear();
                LOG.info("Phase [{}] reset to pending (sinceDate={})", phaseName, sinceDate);
            }
        } else if (!"pending".equals(phase.status)) {
            // 已完成但 completed < total → 说明上次运行不完整，自动重做
            if (phase.completed < phase.total) {
                LOG.info("Phase [{}] was incomplete ({}/{}), re-running", phaseName, phase.completed, phase.total);
                phase.status = "pending";
                phase.completed = 0;
                phase.errors.clear();
            } else {
                LOG.info("Phase [{}] already done/skipped (status={}, {}/{}), skipping",
                    phaseName, phase.status, phase.completed, phase.total);
                return;
            }
        }
        runPhase(progress, phaseName, phase, allCodes, runner, label);
    }

    private void runPhase(BackfillProgress progress, String phaseName,
                          PhaseProgress phase, List<String> allCodes,
                          PhaseRunner runner, String label) {
        phase.status = "running";
        phase.total = allCodes.size();
        saveProgress(progress);

        LOG.info("=== Phase: {} ({}) — {} stocks ===", label, phaseName, allCodes.size());
        int consecutiveErrors = 0;

        boolean aborted = false;

        for (String code : allCodes) {
            if (cancelled || (jobs != null && currentJobId != null && jobs.isCancelled(currentJobId))) {
                phase.status = "cancelled";
                saveProgress(progress);
                return;
            }
            try {
                runner.run(code);
                phase.completed++;
                consecutiveErrors = 0;
            } catch (Exception e) {
                String err = code + ": " + e.getMessage();
                phase.errors.add(err);
                consecutiveErrors++;
                LOG.warn("Backfill [{}] failed for {}: {} (consecutive: {})",
                    phaseName, code, e.getMessage(), consecutiveErrors);
                if (consecutiveErrors >= MAX_CONSECUTIVE_ERRORS) {
                    LOG.error("Too many consecutive errors, stopping phase [{}]", phaseName);
                    aborted = true;
                    break;
                }
            }
            if (phase.completed % 100 == 0) {
                saveProgress(progress);
                LOG.info("  [{}] {}/{}", label, phase.completed, allCodes.size());
            }
            sleep(API_DELAY_MS);
        }
        // 连续错误熔断的相位不是 done — readiness/UI 据此判断数据完整，谎报
        // done 会让缺口隐身到下一轮。
        phase.status = cancelled ? "cancelled" : aborted ? "stopped" : "done";
        saveProgress(progress);
        LOG.info("=== Phase {} done: {}/{} (errors: {}) ===",
            label, phase.completed, allCodes.size(), phase.errors.size());
    }

    // ═══════════════════════════════════════════════════════════════
    // 各阶段实现
    // ═══════════════════════════════════════════════════════════════

    private void backfillStockInfo(String code) throws Exception {
        var identity = stockInfoIndex.getIdentity(code);
        if (identity == null) return;
        if (stockInfoEnricher.peekCache(code) != null) return;
        stockInfoEnricher.enrich(identity);
    }

    private void backfillFundamentals(String code) throws Exception {
        if (sinceDate != null) {
            var earliest = readPorts.fundamentals().earliestDate(code);
            // 检查基本面深度：需要覆盖到 sinceDate 且至少有 2 年数据（YoY 增长需同比2期）
            if (earliest.isPresent() && !earliest.get().isAfter(sinceDate)) {
                var lines = readPorts.fundamentals().queryHistory(code, MarketTime.today(), 90, 16);
                if (lines.size() >= 2) {
                    var years = new java.util.HashSet<String>();
                    for (String line : lines) {
                        try {
                            var obj = com.jujin.freeway.commons.json.JsonUtils.parseObject(line);
                            String ds = obj.getString("reportDate");
                            if (ds != null && ds.length() >= 4) years.add(ds.substring(0, 4));
                        } catch (Exception ignored) {}
                    }
                    if (years.size() >= 2) return; // 有足够深度
                }
            }
        } else {
            if (!readPorts.fundamentals().queryHistory(code, MarketTime.today(), 90, 1).isEmpty()) return;
        }
        dataFeed.collect(DataTopic.FINANCIALS, code, Market.CN);
    }

    private void backfillNews(String code) throws Exception {
        if (sinceDate != null) {
            var latest = readPorts.news().latestDate(code);
            var earliest = readPorts.news().earliestDate(code);
            if (latest.isPresent() && !latest.get().isBefore(MarketTime.today().minusDays(1))
                && earliest.isPresent() && !earliest.get().isAfter(sinceDate)) return;
        } else {
            var latest = readPorts.news().latestDate(code);
            if (latest.isPresent() && !latest.get().isBefore(MarketTime.today().minusDays(1))) return;
        }
        dataFeed.collect(DataTopic.NEWS, code, Market.CN);
    }

    private void backfillFundFlow(String code) throws Exception {
        // 资金流是每日快照，不跳过——每次采集都是当天的增量
        dataFeed.collect(DataTopic.FUND_FLOW, code, Market.CN);
    }

    /**
     * 一致预期 — 机构 EPS/PE/PEG 一致预测。
     *
     * <p>stale 判活用 7 天（不是 1 天）：盈利预测随研报发布调整，节奏是周级，
     * 按日重拉只是重复拿到同一份预测。历史修正序列由调度任务按周补齐。
     */
    private void backfillConsensus(String code) throws Exception {
        var last = readPorts.consensus().latestDate(code);
        if (last.isPresent() && !last.get().isBefore(MarketTime.today().minusDays(7))) return;
        consensusCollector.collect(code);
    }

    private void backfillAnnouncements(String code) throws Exception {
        if (sinceDate != null) {
            var earliest = readPorts.announcements().earliestDate(code);
            if (earliest.isPresent() && !earliest.get().isAfter(sinceDate)) return;
        }
        dataFeed.collect(DataTopic.POLICY, code, Market.CN);
    }

    /**
     * 融资融券 — 增量落盘（无本地数据的股票首次拉近 60 个自然日）。
     *
     * <p>两融是日频数据，因此回填不做"新鲜度跳过"：每次执行都把上游新行补进来，
     * 历史深度由首次全量建立。上游一次返回近 60 日，攒历史的同时覆盖近期修正。
     */
    private void backfillMargin(String code) {
        marginCollector.collect(code);
    }

    /**
     * 估值历史 — 东财日频 PE/PB 增量落盘（分位因子与对账的数据前提）。
     */
    private void backfillValuation(String code) {
        valuationCollector.collect(code);
    }

    /**
     * 复权因子重推 — 东财事件全集 × 新浪幅度合并，覆盖旧的纯东财推导。
     *
     * <p>幂等：推导结果与现存储一致时不动。跑完后历史前复权价会变，
     * 需重跑一次因子预计算（且不可与重推前的回测数字直接对比）。
     */
    private void backfillAdjFactor(String code) {
        // 失败必须冒泡成 phase 错误：旧实现忽略返回值，"全市场 5532/5532、0 错误"
        // 可以对应"0 变化"（幅度源整体不可用 + 静默退化），外部无从察觉。
        int r = adjFactorRebuild.rebuildOne(code);
        if (r < 0) {
            throw new IllegalStateException("复权因子重推失败（分红源/幅度源异常）");
        }
        if (r == 3) {
            throw new IllegalStateException("幅度源无数据而东财有分红 → 未写盘（防口径静默退化）");
        }
        if (r == 4) {
            throw new IllegalStateException("合并序列不健全、退回东财口径 → 未写盘（需人工复核）");
        }
    }

    // ═══════════════════════════════════════════════════════════════
    // 进度持久化
    // ═══════════════════════════════════════════════════════════════

    private synchronized void saveProgress(BackfillProgress progress) {
        progress.updatedAt = Instant.now().toString();
        try {
            Files.createDirectories(progressFile.getParent());
            com.jujin.agent.config.AtomicFile.writeString(progressFile, JsonUtils.toJson(progress.toJson()));
        } catch (IOException e) {
            LOG.warn("Failed to save backfill progress: {}", e.getMessage());
        }
        if (jobs != null && currentJobId != null) {
            String state = "running".equals(progress.status) ? JobStore.RUNNING
                : "cancelled".equals(progress.status) ? JobStore.CANCELLED
                : "completed".equals(progress.status) ? JobStore.DONE
                : "paused".equals(progress.status) ? JobStore.INTERRUPTED
                : JobStore.FAILED;
            jobs.save(new JobStore.Job(currentJobId, "data-backfill", state, percent(progress),
                progress.status, Map.of("progress", progress.toJson()),
                System.currentTimeMillis(), 0));
        }
    }

    private static int percent(BackfillProgress p) {
        return p.percent();
    }

    private static void sleep(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }

    // ═══════════════════════════════════════════════════════════════
    // 数据模型
    // ═══════════════════════════════════════════════════════════════

    /**
     * 整体进度 — 可变 POJO，手动 JSON 序列化/反序列化。
     */
    public static final class BackfillProgress {
        /** 进度文件格式版本（见 {@link StoreFormat}）。 */
        static final int FORMAT_VERSION = 2;

        public String status = "idle";
        public String startedAt;
        public String completedAt;
        public String updatedAt;
        /** 窗口化 K 线的地板日期与窗口天数；旧进度文件没有，启动时补。 */
        public String floorDate;
        public int windowDays;
        /** 近→远的 K 线窗口；v1 旧进度为空。 */
        public List<KlineWindowProgress> klineWindows = new ArrayList<>();
        public Map<String, PhaseProgress> phases = new LinkedHashMap<>();

        /** 0-100：窗口优先；没有窗口时只统计“还没完成”的阶段。 */
        public int percent() {
            long done = 0, total = 0;
            for (var w : klineWindows) {
                done += (long) w.completed + w.skipped + w.failed;
                total += w.total;
            }
            if (total > 0) return (int) Math.min(100, done * 100 / total);

            boolean active = false;
            long activeDone = 0, activeTotal = 0, allDone = 0, allTotal = 0;
            for (var ph : phases.values()) {
                allDone += ph.completed;
                allTotal += ph.total;
                if (!"done".equals(ph.status) && !"cancelled".equals(ph.status)
                    && !"stopped".equals(ph.status) && !"failed".equals(ph.status)) {
                    active = true;
                    activeDone += ph.completed;
                    activeTotal += ph.total;
                }
            }
            if (active) {
                return activeTotal > 0
                    ? (int) Math.min(100, activeDone * 100 / activeTotal) : 0;
            }
            return allTotal > 0 ? (int) Math.min(100, allDone * 100 / allTotal) : 0;
        }

        public Map<String, Object> toJson() {
            var m = new LinkedHashMap<String, Object>();
            StoreFormat.putVersion(m, FORMAT_VERSION);
            m.put("status", status);
            m.put("startedAt", startedAt);
            m.put("completedAt", completedAt);
            m.put("updatedAt", updatedAt);
            m.put("floorDate", floorDate);
            m.put("windowDays", windowDays);
            var wm = new ArrayList<Object>();
            for (var w : klineWindows) wm.add(w.toJson());
            m.put("klineWindows", wm);
            var pm = new LinkedHashMap<String, Object>();
            for (var e : phases.entrySet()) pm.put(e.getKey(), e.getValue().toJson());
            m.put("phases", pm);
            return m;
        }

        static BackfillProgress fromJson(JsonObject obj) {
            var p = new BackfillProgress();
            StoreFormat.readVersion(obj); // 版本记录（旧文件无 v 视为 v1），结构兼容
            var s = obj.getString("status");
            p.status = s != null ? s : "idle";
            p.startedAt = obj.getString("startedAt");
            p.completedAt = obj.getString("completedAt");
            p.updatedAt = obj.getString("updatedAt");
            p.floorDate = obj.getString("floorDate");
            var wd = obj.getInt("windowDays");
            p.windowDays = wd != null ? wd : 0;
            var wa = obj.getArray("klineWindows");
            if (wa != null) {
                for (int i = 0; i < wa.size(); i++) {
                    var w = wa.getObject(i);
                    if (w != null) p.klineWindows.add(KlineWindowProgress.fromJson(w));
                }
            }
            var phasesObj = obj.getObject("phases");
            if (phasesObj != null) {
                for (var key : phasesObj.keySet()) {
                    var v = phasesObj.getObject(key);
                    if (v != null) p.phases.put(key, PhaseProgress.fromJson(key, v));
                }
            }
            return p;
        }
    }

    /**
     * 单阶段进度 — 可变 POJO。
     */
    public static final class PhaseProgress {
        public String status = "pending";
        public int completed;
        public int total;
        public List<String> errors = new ArrayList<>();

        public Map<String, Object> toJson() {
            var m = new LinkedHashMap<String, Object>();
            m.put("status", status);
            m.put("completed", completed);
            m.put("total", total);
            m.put("errors", List.copyOf(errors));
            return m;
        }

        static PhaseProgress fromJson(String name, JsonObject obj) {
            var p = new PhaseProgress();
            var ps = obj.getString("status");
            p.status = ps != null ? ps : "pending";
            var pc = obj.getInt("completed");
            p.completed = pc != null ? pc : 0;
            var pt = obj.getInt("total");
            p.total = pt != null ? pt : 0;
            var errArr = obj.getArray("errors");
            if (errArr != null) {
                for (int i = 0; i < errArr.size(); i++)
                    p.errors.add(errArr.getString(i));
            }
            return p;
        }
    }

    @FunctionalInterface
    private interface PhaseRunner {
        void run(String code) throws Exception;
    }
}
