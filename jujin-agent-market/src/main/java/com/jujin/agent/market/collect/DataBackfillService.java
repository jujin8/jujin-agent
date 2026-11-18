package com.jujin.agent.market.collect;

import com.jujin.agent.storage.StockInfo;

import com.jujin.agent.storage.db.AdjFactorStore;
import com.jujin.agent.storage.db.AnnouncementsCache;
import com.jujin.agent.storage.db.ConsensusCache;
import com.jujin.agent.storage.db.FinDataStore;
import com.jujin.agent.storage.db.FundFlowCache;
import com.jujin.agent.storage.db.KlineStore;
import com.jujin.agent.storage.db.NewsCache;

import com.jujin.agent.storage.*;
import com.jujin.agent.market.adapter.DbKLineAdapter;
import com.jujin.agent.indicators.TechnicalSummary;
import com.jujin.agent.storage.model.DataTopic;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import com.jujin.agent.market.derive.AdjFactorRebuildService;
import com.jujin.agent.market.collect.ConsensusCollector;
import com.jujin.agent.market.service.DataFeed;
import com.jujin.agent.market.collect.MarginCollector;
import com.jujin.agent.storage.Market;
import com.jujin.agent.market.index.StockInfoEnricher;
import com.jujin.agent.market.index.StockInfoIndex;
import com.jujin.agent.storage.StoragePaths;
import com.jujin.agent.storage.StoreFormat;
import com.jujin.agent.market.client.TencentFqKLineClient;
import com.jujin.agent.market.collect.ValuationCollector;
import com.jujin.agent.storage.model.KlinePeriod;
import com.jujin.agent.runtime.job.JobStore;

/**
 * 全量A股数据预采集引擎 — 把 5534 只股票的诊股前置信息拉到本地缓存。
 *
 * <p>与现有 DataFeed/TopicDataResolver 体系互补：负责批量预填缓存，
 * 诊股时 TopicDataResolver 的 persistent cache 命中就不再走 live fetch。
 *
 * <h3>阶段</h3>
 * <ol>
 *   <li>{@code stock_info} — StockInfo 富化（行业/概念标签）</li>
 *   <li>{@code kline_daily} — K-line 日线</li>
 *   <li>{@code kline_weekly} — K-line 周线</li>
 *   <li>{@code kline_monthly} — K-line 月线</li>
 *   <li>{@code fundamentals} — 基本面数据</li>
 *   <li>{@code news} — 新闻数据</li>
 *   <li>{@code fundflow} — 资金流数据</li>
 *   <li>{@code announcements} — 公告数据</li>
 * </ol>
 */
public final class DataBackfillService {

    private static final Logger LOG = LoggerFactory.getLogger(DataBackfillService.class);

    private static final long API_DELAY_MS = 200;
    /** 因子引擎需要至少 120 根日 K（用于 MOMENTUM/PRICE52W）。 */
    private static final int MIN_DAILY_BARS_FOR_FACTORS = 120;
    private static final int MAX_CONSECUTIVE_ERRORS = 10;

    private final StockInfoIndex stockInfoIndex;
    private final StockInfoEnricher stockInfoEnricher;
    private final KlineStore klineStore;
    private final TencentFqKLineClient tencentFqKLineClient;
    private final com.jujin.agent.market.derive.KLineAmountEnricher amountEnricher;
    private final DataFeed dataFeed;
    private final NewsCache newsCache;
    private final FinDataStore finDataStore;
    private final FundFlowCache fundFlowCache;
    private final AnnouncementsCache announcementsCache;
    private final ConsensusCache consensusCache;
    private final ConsensusCollector consensusCollector;
    private final MarginCollector marginCollector;
    private final AdjFactorRebuildService adjFactorRebuild;
    private final ValuationCollector valuationCollector;
    private final Path progressFile;

    private final AtomicBoolean running = new AtomicBoolean(false);
    private volatile boolean cancelled;
    private final JobStore jobs;
    private volatile String currentJobId;
    /** If non-null, re-check all stocks for coverage back to this date. */
    private volatile LocalDate sinceDate;

    @Inject
    public DataBackfillService(
            @Inject("homeDir") Path homeDir,
            StockInfoIndex stockInfoIndex,
            StockInfoEnricher stockInfoEnricher,
            KlineStore klineStore,
            TencentFqKLineClient tencentFqKLineClient,
            com.jujin.agent.market.derive.KLineAmountEnricher amountEnricher,
            DataFeed dataFeed,
            NewsCache newsCache,
            FinDataStore finDataStore,
            FundFlowCache fundFlowCache,
            AnnouncementsCache announcementsCache,
            ConsensusCache consensusCache,
            ConsensusCollector consensusCollector,
            MarginCollector marginCollector,
            AdjFactorRebuildService adjFactorRebuild,
            ValuationCollector valuationCollector,
            JobStore jobs) {
        this.stockInfoIndex = stockInfoIndex;
        this.stockInfoEnricher = stockInfoEnricher;
        this.klineStore = klineStore;
        this.tencentFqKLineClient = tencentFqKLineClient;
        this.amountEnricher = amountEnricher;
        this.dataFeed = dataFeed;
        this.newsCache = newsCache;
        this.finDataStore = finDataStore;
        this.fundFlowCache = fundFlowCache;
        this.announcementsCache = announcementsCache;
        this.consensusCache = consensusCache;
        this.consensusCollector = consensusCollector;
        this.marginCollector = marginCollector;
        this.adjFactorRebuild = adjFactorRebuild;
        this.valuationCollector = valuationCollector;
        this.jobs = jobs;
        this.progressFile = homeDir.resolve(StoragePaths.RUNTIME_BACKFILL);
    }

    // ═══════════════════════════════════════════════════════════════
    // 公开 API
    // ═══════════════════════════════════════════════════════════════

    /** 是否正在运行 —— 本副本在跑，或共享 job 状态里还有 RUNNING（其他副本在跑）。 */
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
     * 启动回填。
     *
     * @param phases   要运行的阶段列表。null 或空表示全部。
     * @param codes    限定股票列表。null 或空表示全部 CN 股票。
     * @param sinceDate 如果非 null，检查数据覆盖范围是否回退至此日期，
     *                  已有足够数据则跳过。同时重置进度状态使阶段重新运行。
     */
    public BackfillProgress backfill(Set<String> phases, List<String> codes, LocalDate sinceDate) {
        if (!running.compareAndSet(false, true)) {
            LOG.warn("Backfill already running");
            return loadProgress();
        }
        cancelled = false;
        this.sinceDate = sinceDate;
        currentJobId = "backfill-" + System.currentTimeMillis();
        try {
            return runBackfill(phases, codes);
        } catch (RuntimeException e) {
            if (jobs != null && currentJobId != null) {
                var last = loadProgress();
                String why = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
                jobs.save(new JobStore.Job(currentJobId, "data-backfill", JobStore.FAILED, 0,
                    why, Map.of("progress", last.toJson()), System.currentTimeMillis(), 0));
            }
            throw e;
        } finally {
            this.sinceDate = null;
            running.set(false);
            currentJobId = null;
        }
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
        stockInfoIndex.ensureLoaded();
        var allCodes = (codes != null && !codes.isEmpty())
            ? codes
            : stockInfoIndex.allCnCodes();

        if (allCodes.isEmpty()) {
            LOG.warn("No CN stocks found to backfill");
            return new BackfillProgress();
        }

        LOG.info("Backfill started for {} stocks, phases: {}",
            allCodes.size(), phases != null ? phases : "all");

        var progress = loadProgress();
        progress.status = "running";
        progress.startedAt = Instant.now().toString();

        runPhaseIfRequested(phases, progress, "stock_info", allCodes, this::backfillStockInfo, "行业/概念富化");
        runPhaseIfRequested(phases, progress, "kline_daily", allCodes, this::backfillKLineDaily, "K线日线");
        runPhaseIfRequested(phases, progress, "kline_weekly", allCodes, this::backfillKLineWeekly, "K线周线");
        runPhaseIfRequested(phases, progress, "kline_monthly", allCodes, this::backfillKLineMonthly, "K线月线");
        runPhaseIfRequested(phases, progress, "fundamentals", allCodes, this::backfillFundamentals, "基本面");
        runPhaseIfRequested(phases, progress, "news", allCodes, this::backfillNews, "新闻");
        runPhaseIfRequested(phases, progress, "consensus", allCodes, this::backfillConsensus, "一致预期");
        runPhaseIfRequested(phases, progress, "fundflow", allCodes, this::backfillFundFlow, "资金流");
        runPhaseIfRequested(phases, progress, "announcements", allCodes, this::backfillAnnouncements, "公告");
        runPhaseIfRequested(phases, progress, "margin", allCodes, this::backfillMargin, "融资融券");
        runPhaseIfRequested(phases, progress, "adjfactor", allCodes, this::backfillAdjFactor, "复权因子重推");
        runPhaseIfRequested(phases, progress, "valuation", allCodes, this::backfillValuation, "估值历史");

        progress.status = cancelled ? "cancelled" : "completed";
        progress.completedAt = Instant.now().toString();
        saveProgress(progress);
        LOG.info("Backfill completed. {} phases done.", progress.phases.size());
        return progress;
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

    private void backfillKLineDaily(String code) throws Exception {
        var latest = klineStore.latestDate(code, Market.CN, KlinePeriod.DAILY);
        if (sinceDate != null) {
            var earliest = klineStore.earliestDate(code, Market.CN, KlinePeriod.DAILY);
            var count = klineStore.recordCount(code, Market.CN, KlinePeriod.DAILY);
            // 检查新鲜度 + K线深度（因子引擎需要 ≥120 根且覆盖到 sinceDate）
            boolean fresh = latest.isPresent() && !latest.get().isBefore(LocalDate.now().minusDays(1));
            boolean deep = earliest.isPresent() && !earliest.get().isAfter(sinceDate);
            // 中间缺口检测：首尾覆盖 ≠ 完整——相邻数据之间缺失交易日（容差 5 天，
            // 容忍短停牌）也会触发重新深拉，upsert 按日期合并自动补洞。
            boolean gapless = true;
            if (deep && count >= MIN_DAILY_BARS_FOR_FACTORS) {
                try {
                    gapless = klineStore.detectGaps(code, Market.CN, KlinePeriod.DAILY, 5).isEmpty();
                } catch (Exception e) {
                    gapless = false; // 检测失败视为有缺口，重新拉取
                }
            }
            if (fresh && deep && gapless && count >= MIN_DAILY_BARS_FOR_FACTORS) return;
        } else {
            if (latest.isPresent() && !latest.get().isBefore(LocalDate.now().minusDays(1))) return;
        }

        // 优先腾讯前复权深拉历史（真实价，覆盖到 sinceDate，分页至 2015-01）——
        // 2026-08-20 修复：原 mootdx 深拉为不复权原始价（除权日跳空被回测误判为亏损），
        // 与回测引擎（无送转股数调整）不匹配，故 KlineStore 的 CN 日 K 统一改由腾讯真实价持久化。
        // 复权因子由东财分红记录推导存 AdjFactorStore，读取时 KlineStore 转前复权（方案 A）。
        try {
            var bars = tencentFqKLineClient.fetchRaw(code, Market.CN,
                LocalDate.of(2015, 1, 1), LocalDate.now());
            if (bars != null && !bars.isEmpty()) {
                // 字段级源组合：腾讯 OHLCV + 东财真实成交额（失败降级为估算）。
                var enriched = amountEnricher != null
                    ? amountEnricher.enrich(code, Market.CN, bars)
                    : List.copyOf(bars);
                klineStore.upsert(enriched, code, Market.CN, KlinePeriod.DAILY);
                refreshFactors(code);
                return;
            }
        } catch (Exception e) {
            LOG.warn("tencent fq primary path failed for {}, falling back: {}", code, e.getMessage());
        }
        // 走 DataFeed 的适配器优先级链 + 健康感知路由（腾讯前复权为首位）。
        // 排除 db-kline（本地缓存适配器）：否则只要本地有窗口内数据链就停在缓存，
        // 网络刷新永不执行（历史缺陷：回填永不刷新陈旧数据）。
        // 全部适配器失败则本轮不写：不以不复权源覆盖 KlineStore 前复权口径。
        dataFeed.fetch(DataTopic.KLINE_DAILY, code, Market.CN, Set.of(DbKLineAdapter.NAME));
    }

    /**
     * 复权因子刷新 — <b>委托唯一口径</b>（{@link AdjFactorRebuildService}）。
     *
     * <p>此处原先直接调 {@code AdjFactorStore.buildFromDividends}（纯东财旧口径）
     * 覆盖写盘，与实时采集路径一起构成"重推后被静默回退"的第二个根因
     * （2026-10-16 统一）。因子推导由重推服务自行从 KlineStore 取数，
     * 确保与全市场重推同源。
     */
    private void refreshFactors(String code) {
        if (adjFactorRebuild == null) return;
        try {
            adjFactorRebuild.rebuildOne(code);
        } catch (Exception e) {
            LOG.debug("refresh adj factor failed for {}: {}", code, e.getMessage());
        }
    }

    private void backfillKLineWeekly(String code) throws Exception {
        var latest = klineStore.latestDate(code, Market.CN, KlinePeriod.WEEKLY);
        if (sinceDate != null) {
            var earliest = klineStore.earliestDate(code, Market.CN, KlinePeriod.WEEKLY);
            if (latest.isPresent() && !latest.get().isBefore(LocalDate.now().minusDays(7))
                && earliest.isPresent() && !earliest.get().isAfter(sinceDate)) return;
        } else {
            if (latest.isPresent() && !latest.get().isBefore(LocalDate.now().minusDays(7))) return;
        }
        var items = dataFeed.fetch(DataTopic.KLINE_WEEKLY, code, Market.CN, Set.of(DbKLineAdapter.NAME));
        if (items.isEmpty()) derivePeriodFromDaily(code, KlinePeriod.WEEKLY);
    }

    private void backfillKLineMonthly(String code) throws Exception {
        var latest = klineStore.latestDate(code, Market.CN, KlinePeriod.MONTHLY);
        if (sinceDate != null) {
            var earliest = klineStore.earliestDate(code, Market.CN, KlinePeriod.MONTHLY);
            if (latest.isPresent() && !latest.get().isBefore(LocalDate.now().minusDays(30))
                && earliest.isPresent() && !earliest.get().isAfter(sinceDate)) return;
        } else {
            if (latest.isPresent() && !latest.get().isBefore(LocalDate.now().minusDays(30))) return;
        }
        var items = dataFeed.fetch(DataTopic.KLINE_MONTHLY, code, Market.CN, Set.of(DbKLineAdapter.NAME));
        if (items.isEmpty()) derivePeriodFromDaily(code, KlinePeriod.MONTHLY);
    }

    /** 从日线派生周线/月线（外部适配器无原生周期数据时的兜底）。
     *
     * <p>必须读<b>原始价</b>（{@code queryRaw}）：方案 A 约定周/月线与日线同为不复权口径，
     * 读取时再统一应用复权因子。旧实现用 {@code query}（前复权）写了 197 个周线 /
     * 884 个月线文件的前复权值（2026-10-19 修复），前端/诊断再叠加因子即双重缩放。 */
    private void derivePeriodFromDaily(String code, KlinePeriod period) throws Exception {
        var daily = klineStore.queryRaw(code, Market.CN, KlinePeriod.DAILY,
            LocalDate.now().minusDays(1000), LocalDate.now());
        if (daily == null || daily.size() < 20) return;
        if (period == KlinePeriod.WEEKLY) {
            var w = TechnicalSummary.computeWeekly(daily);
            if (w != null && !w.bars().isEmpty())
                klineStore.upsert(w.bars(), code, Market.CN, period);
        } else {
            var m = TechnicalSummary.computeMonthly(daily);
            if (m != null && !m.bars().isEmpty())
                klineStore.upsert(m.bars(), code, Market.CN, period);
        }
    }

    private void backfillFundamentals(String code) throws Exception {
        if (sinceDate != null) {
            var earliest = finDataStore.earliestDate(code);
            // 检查基本面深度：需要覆盖到 sinceDate 且至少有 2 年数据（YoY 增长需同比2期）
            if (earliest.isPresent() && !earliest.get().isAfter(sinceDate)) {
                var lines = finDataStore.queryHistory(code, LocalDate.now(), 90, 16);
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
            if (!finDataStore.query(code, LocalDate.now()).isBlank()) return;
        }
        dataFeed.collect(DataTopic.FINANCIALS, code, Market.CN);
    }

    private void backfillNews(String code) throws Exception {
        if (sinceDate != null) {
            var latest = newsCache.latestDate(code);
            var earliest = newsCache.earliestDate(code);
            if (latest.isPresent() && !latest.get().isBefore(LocalDate.now().minusDays(1))
                && earliest.isPresent() && !earliest.get().isAfter(sinceDate)) return;
        } else {
            var latest = newsCache.latestDate(code);
            if (latest.isPresent() && !latest.get().isBefore(LocalDate.now().minusDays(1))) return;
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
        var last = consensusCache.latestDate(code);
        if (last.isPresent() && !last.get().isBefore(LocalDate.now().minusDays(7))) return;
        consensusCollector.collect(code);
    }

    private void backfillAnnouncements(String code) throws Exception {
        if (sinceDate != null) {
            var earliest = announcementsCache.earliestDate(code);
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
        try {
            Files.createDirectories(progressFile.getParent());
            com.jujin.agent.storage.AtomicFile.writeString(progressFile, JsonUtils.toJson(progress.toJson()));
        } catch (IOException e) {
            LOG.warn("Failed to save backfill progress: {}", e.getMessage());
        }
        if (jobs != null && currentJobId != null) {
            String state = "running".equals(progress.status) ? JobStore.RUNNING
                : "cancelled".equals(progress.status) ? JobStore.CANCELLED
                : "completed".equals(progress.status) ? JobStore.DONE : JobStore.FAILED;
            jobs.save(new JobStore.Job(currentJobId, "data-backfill", state, 0,
                progress.status, Map.of("progress", progress.toJson()),
                System.currentTimeMillis(), 0));
        }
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
        static final int FORMAT_VERSION = 1;

        public String status = "idle";
        public String startedAt;
        public String completedAt;
        public Map<String, PhaseProgress> phases = new LinkedHashMap<>();

        public Map<String, Object> toJson() {
            var m = new LinkedHashMap<String, Object>();
            StoreFormat.putVersion(m, FORMAT_VERSION);
            m.put("status", status);
            m.put("startedAt", startedAt);
            m.put("completedAt", completedAt);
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
