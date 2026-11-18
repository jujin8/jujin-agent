package com.jujin.agent.quant.precompute;

import com.jujin.agent.storage.KLineBar;
import com.jujin.agent.storage.Market;
import com.jujin.agent.market.service.SectorRSService;
import com.jujin.agent.market.index.StockInfoIndex;
import com.jujin.agent.storage.TradingCalendar;
import com.jujin.agent.storage.port.MarketContextRow;
import com.jujin.agent.quant.contract.UniverseFilter;
import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import com.jujin.agent.quant.factor.Factor;
import com.jujin.agent.quant.factor.FactorEngine;
import com.jujin.agent.quant.factor.SectorHeatService;
import com.jujin.agent.quant.factor.TimingScoreUtil;
import com.jujin.agent.quant.factor.TechPrecomputeService;
import com.jujin.agent.quant.factor.PrecomputeGlobals;
import com.jujin.agent.runtime.job.JobStore;
import com.jujin.agent.storage.model.KlinePeriod;
import com.jujin.agent.storage.port.FactorRow;
import com.jujin.agent.storage.port.SnapshotRow;
import com.jujin.agent.storage.port.KlineReadPort;
import com.jujin.agent.storage.port.FactorStorePort;
import com.jujin.agent.storage.port.MarketSnapshotPort;
import com.jujin.agent.storage.port.MarginRecord;
import com.jujin.agent.storage.port.Snapshot;
import com.jujin.agent.storage.port.ValuationRecord;
import com.jujin.agent.storage.port.FundamentalPort;
import com.jujin.agent.storage.port.ValuationPort;
import com.jujin.agent.storage.port.MarginPort;
import com.jujin.agent.storage.port.ConsensusPort;

/**
 * 预处理（Precomputation）总入口。
 *
 * <p>整个系统分三大块：<b>数据层（准备数据）→ 预处理 → 回测</b>。
 * 本类负责预处理阶段，产出回测所需的全部派生数据。
 *
 * <h3>预处理是什么？</h3>
 * 把<b>已存在于本地缓存</b>的原始行情/基本面数据做纯数学变换，
 * 产出回测可直接读取的派生数据。基础数据不变就不需要重算。
 * "拉数据"（下载 K 线/基本面到本地缓存）不属于预处理，
 * 由数据层（{@code KlineReadPort} / {@code FundamentalPort} 等）在首次调用时自动完成。
 *
 * <h3>预处理包含两个独立步骤</h3>
 * <ul>
 *   <li><b>策略因子</b>（含市场上下文 + 股价/元信息）— {@link FactorEngine}</li>
 *   <li><b>技术指标</b> — {@link TechPrecomputeService}</li>
 * </ul>
 * 两步骤各自独立运行（可并发）、写入不同表，互不依赖。
 * 分别由 `POST /api/precompute/factor` / `POST /api/precompute/tech` 触发。
 *
 * <h3>预处理不包含</h3>
 * <ul>
 *   <li>拉取外部数据（属于数据层）</li>
 *   <li>策略加权分 — 依赖因子权重，在评分/回测阶段实时计算</li>
 *   <li>截面排名/分位数 — 需全市场同日期对比</li>
 *   <li>组合绩效 — 收益率/夏普/最大回撤</li>
 *   <li>择时持仓比例 — 如 deployMultiplier(timingScore)</li>
 * </ul>
 * 以上在回测阶段实时计算。
 *
 * <h3>回测的关键约束</h3>
 * <strong>回测不能从基础数据（K 线文件/基本面缓存等）直接计算任何东西，
 * 只能从预处理结果读取。</strong>如果预处理结果缺少某只股票某日期的数据，
 * 回测应报错提示先跑预计算，而不是自己临时去算。
 *
 * <h3>并发模型</h3>
 * 每只股票一个虚拟线程，批次写入 H2（每 200 只股票算完统一刷一次），
 * 避免 H2 连接争用。
 *
 * <h3>增量模式</h3>
 * 指定 {@code from} 为已有数据的最新日期+1 即可只算新数据。
 * 范围外旧数据保留不变。如需从零开始请调 {@link FactorStorePort#truncateAll()} 后重跑。
 *
 * <p>增量与全量走**同一套步骤**（市场上下文 → 策略因子 → 技术指标）。此前增量只做前两步，
 * 于是日常 15:30 的 sync 永远不会补技术指标：一次"重建因子库"之后 {@code tech_indicators}
 * 会长期为空，而 MACD/RSI/BOLL 这几个因子会按 NEUTRAL(50) 静默参与评分。
 */
public final class FactorPrecomputeService {

    private static final Logger LOG = LoggerFactory.getLogger(FactorPrecomputeService.class);

    /** 边算边写：writer 单批次行数（与 H2 executeBatch 粒度一致）。 */
    private static final int WRITE_BATCH_SIZE = 5000;

    /** 队列哨兵：通知 writer 线程收尾。 */
    private static final StockResult POISON = new StockResult(List.of(), List.of());

    /** 每批并发股票数 */


    // ── 进度跟踪（volatile，允许外部轮询） ──
    /** CAS 认领 — 旧 check-then-set 允许两个批次同时起跑（BatchScoringService 已是正确示范）。 */
    private static final java.util.concurrent.atomic.AtomicBoolean RUNNING =
        new java.util.concurrent.atomic.AtomicBoolean(false);
    private volatile int progressTotal = 0;
    private volatile int progressDone = 0;
    private volatile int progressBatch = 0;
    private volatile String progressPhase = "idle"; // idle / market-ctx / factors / writing / done
    private final JobStore jobs;
    private volatile String currentJobId;
    private volatile boolean jobFailed;

    private final FactorEngine factorEngine;
    private final StockInfoIndex stockInfoIndex;
    private final KlineReadPort klineStore;
    private final FundamentalPort finDataStore;
    private final FactorStorePort store;
    private final MarketSnapshotPort marketStore;
    private final SectorHeatService sectorHeatService;
    private final SectorRSService sectorRSService;
    private final TechPrecomputeService techPrecomputeService;
    private final ConsensusPort consensusCache;
    private final MarginPort marginCache;
    private final ValuationPort valuationCache;

    @Inject
    public FactorPrecomputeService(FactorEngine factorEngine,
                                    StockInfoIndex stockInfoIndex,
                                    KlineReadPort klineStore,
                                    FundamentalPort finDataStore,
                                    FactorStorePort store,
                                    MarketSnapshotPort marketStore,
                                    SectorHeatService sectorHeatService,
                                    SectorRSService sectorRSService,
                                    TechPrecomputeService techPrecomputeService,
                                    ConsensusPort consensusCache,
                                    MarginPort marginCache,
                                    ValuationPort valuationCache,
                                    JobStore jobs) {
        this.factorEngine = factorEngine;
        this.stockInfoIndex = stockInfoIndex;
        this.klineStore = klineStore;
        this.finDataStore = finDataStore;
        this.store = store;
        this.marketStore = marketStore;
        this.sectorHeatService = sectorHeatService;
        this.sectorRSService = sectorRSService;
        this.techPrecomputeService = techPrecomputeService;
        this.consensusCache = consensusCache;
        this.marginCache = marginCache;
        this.valuationCache = valuationCache;
        this.jobs = jobs;
    }

    // ═══════════════════════════════════════════════════════════════
    // 主入口
    // ═══════════════════════════════════════════════════════════════

    /**
     * 全量预计算入口 — 两步骤回测的「步骤一」。
     *
     * <p>执行流程：
     * <ol>
     *   <li>计算每日市场上下文（择时分/回撤/趋势/板块热度）</li>
     *   <li>计算全市场全部股票的因子强度 + 元信息（每只股票一个 VT）</li>
     * </ol>
     *
     * <p>幂等：写入使用方言无关 upsert（{@code dialect.upsertClause}，原为 H2 专有 {@code MERGE INTO}），
     * 相同主键自动覆盖，范围外旧数据保留不变。
     * 如需从零开始请调 {@link FactorStorePort#truncateAll()} 后重跑。
     *
     * @param from 起始日期（含）
     * @param to   截止日期（含）
     */
    /**
     * 预计算前检查基础数据就绪状态。
     * 扫描所有因子的数据依赖（K线/基本面/打板缓存），
     * 报告覆盖缺口并给出修复建议。
     *
     * @param from 回测起始日期（含）
     * @param to   回测截止日期（含）
     * @return 就绪报告
     */
    public ReadinessReport checkReadiness(LocalDate from, LocalDate to) {
        var issues = new ArrayList<String>();
        var tradingDays = collectTradingDays(from, to);
        if (tradingDays.isEmpty()) {
            return new ReadinessReport(false, List.of("日期范围内无交易日"), Map.of(), Map.of());
        }
        LocalDate firstDay = tradingDays.get(0);
        // 给 5 天缓冲：周末+数据采集延迟可能导致最新K线比to参数早几天
        LocalDate lastDay = tradingDays.get(tradingDays.size() - 1).minusDays(5);

        // ── K 线覆盖率（随机抽样 50 只 + 诊断日志）──
        var allCodes = stockInfoIndex.allCnCodes();
        var sampled = new ArrayList<>(allCodes);
        java.util.Collections.shuffle(sampled);
        int klineOk = 0, klineTotal = Math.min(50, sampled.size());
        int fileNotFound = 0, rangeFail = 0, ioError = 0;
        for (int i = 0; i < klineTotal; i++) {
            try {
                var code = sampled.get(i);
                var earliest = klineStore.earliestDate(code, Market.CN, KlinePeriod.DAILY);
                var latest = klineStore.latestDate(code, Market.CN, KlinePeriod.DAILY);
                if (earliest.isEmpty() || latest.isEmpty()) {
                    fileNotFound++;
                    if (i < 3) LOG.debug("K线文件缺失: {}", code);
                    continue;
                }
                var enoughHistory = earliest.get().isBefore(firstDay)
                    || klineStore.count(code, Market.CN, KlinePeriod.DAILY) >= 250;
                if (!enoughHistory || latest.get().isBefore(lastDay)) {
                    rangeFail++;
                    if (i < 3) LOG.debug("K线范围不足: {} [{}, {}] need [{}, {}]",
                        code, earliest.get(), latest.get(), firstDay, lastDay);
                    continue;
                }
                klineOk++;
            } catch (Exception e) {
                ioError++;
                if (ioError <= 2) LOG.warn("K线读取异常 ({}): {}", sampled.get(i), e.getMessage());
            }
        }
        boolean klineReady = klineOk >= klineTotal * 0.9;
        if (!klineReady) {
            issues.add(String.format("K线覆盖率 %d/%d (文件缺失%d 范围不足%d IO异常%d)",
                klineOk, klineTotal, fileNotFound, rangeFail, ioError));
        }

        // ── 基本面覆盖率（抽样 5 个交易日）──
        int fundOk = 0, fundTotal = 0;
        try {
            int step = Math.max(1, tradingDays.size() / 5);
            for (int i = 0; i < tradingDays.size() && fundTotal < 5; i += step) {
                fundTotal++;
                // 抽样 10 只股票查该日是否有基本面数据（fin_data 按季度存，查最近季度即可）
                int codeSample = Math.min(10, allCodes.size());
                int hasFund = 0;
                for (int j = 0; j < codeSample; j++) {
                    var lines = finDataStore.queryHistory(allCodes.get(j), tradingDays.get(i), 365, 1);
                    if (!lines.isEmpty()) hasFund++;
                }
                if (hasFund >= codeSample * 0.5) fundOk++;
            }
        } catch (Exception e) {
            LOG.debug("Fundamental readiness check failed: {}", e.getMessage());
        }
        boolean fundReady = fundOk >= fundTotal * 0.8;
        if (!fundReady && fundTotal > 0) {
            issues.add(String.format("基本面数据覆盖率 %d/%d（需≥80%%），请调用 POST /api/data/collect",
                fundOk, fundTotal));
        }

        // ── 按因子 DataDep 分类 ──
        var readyFactors = new ArrayList<Factor>();
        var skippedFactors = new ArrayList<Factor>();
        for (Factor f : Factor.values()) {
            var deps = f.dataDeps();
            if (deps == null) {
                LOG.warn("Factor.{} 未注册 DataDep，将跳过", f.name());
                skippedFactors.add(f);
                continue;
            }
            boolean ok = true;
            StringBuilder skipReason = new StringBuilder();
            if (deps.contains(Factor.DataDep.KLINE) && !klineReady) {
                ok = false; skipReason.append("K线不足 ");
            }
            if (deps.contains(Factor.DataDep.FUNDAMENTALS) && !fundReady) {
                ok = false; skipReason.append("基本面不足 ");
            }
            if (deps.contains(Factor.DataDep.LIMIT_UP_CACHE)) {
                ok = false; skipReason.append("打板缓存(precompute自动跳过) ");
            }
            if (deps.contains(Factor.DataDep.REALTIME_ONLY)) {
                ok = false; skipReason.append("仅实时可用 ");
            }
            if (ok) readyFactors.add(f);
            else skippedFactors.add(f);
        }

        if (!issues.isEmpty() || !skippedFactors.isEmpty()) {
            LOG.info("=== Precompute Readiness [{}, {}] ===", from, to);
            LOG.info("  K线: {} (抽样 {} 只, 覆盖 {} 只)", klineReady ? "✅" : "❌", klineTotal, klineOk);
            LOG.info("  基本面: {} (抽样 {} 日)", fundReady ? "✅" : "❌", fundTotal);
            LOG.info("  可算因子: {} 个", readyFactors.size());
            if (!skippedFactors.isEmpty()) {
                var names = skippedFactors.stream().map(Enum::name).toList();
                LOG.info("  跳过因子: {}", String.join(", ", names));
            }
            for (String issue : issues) LOG.warn("  ⚠ {}", issue);
        }

        return new ReadinessReport(klineReady && fundReady, List.copyOf(issues),
            Map.copyOf(buildFactorMap(readyFactors, true)),
            Map.copyOf(buildFactorMap(skippedFactors, false)));
    }

    private static Map<String, Boolean> buildFactorMap(List<Factor> factors, boolean ready) {
        return factors.stream().collect(java.util.stream.Collectors.toMap(
            Enum::name, f -> ready, (a, b) -> a, java.util.LinkedHashMap::new));
    }

    public record ReadinessReport(boolean ready, List<String> issues,
                                   Map<String, Boolean> readyFactors,
                                   Map<String, Boolean> skippedFactors) {}

    public void precomputeAll(LocalDate from, LocalDate to) {
        claimRunning("预计算");
        startJob("all", from, to);
        long t0 = System.currentTimeMillis();
        LOG.info("=== FactorPrecomputeService: precomputing [{}, {}] ===", from, to);

        RUNNING.set(true);
        sectorHeatService.freeze();  // 冻结板块快照 — 批次内因子确定
        try {
            // 就绪检查（不阻断，只报告）
            var report = checkReadiness(from, to);
            if (!report.ready()) {
                LOG.warn("预计算数据就绪检查未通过，以下因子将跳过:");
                report.skippedFactors().forEach((name, _skip) -> LOG.warn("  - {}", name));
                for (String issue : report.issues()) LOG.warn("  {}", issue);
            }

            // Step 1: 预计算每日市场上下文 — 基准指数择时分+回撤+趋势+板块热度
            // 全市场共一份，每日期独立 VT 并发，结果汇总后写入 H2
            progressPhase = "market-ctx";
            persistProgress();
            precomputeMarketContext(from, to);

            // Step 2: 预计算全市场股票因子 — 每只股票一个 VT，5534 只同时提交
            // 因子用 FactorEngine.computeBatch() 一次加载全量 K 线，内存逐日切片算
            progressPhase = "factors";
            persistProgress();
            precomputeAllStockFactorsInternal(from, to);

            // Step 3: 技术指标预计算（MACD/RSI/KDJ/Bollinger），独立于策略因子
            // 只依赖 K 线 OHLCV，不依赖策略权重
            progressPhase = "tech";
            persistProgress();
            techPrecomputeService.precomputeAll(from, to);

            long elapsed = System.currentTimeMillis() - t0;
            long count = store.totalFactorCount();
            progressPhase = "done";
            persistProgress();
            LOG.info("=== FactorPrecomputeService: done ({} rows, {}ms) ===", count, elapsed);
        } catch (RuntimeException e) {
            jobFailed = true;
            throw e;
        } finally {
            releaseRunningLock();
        }
    }

    /**
     * 增量添加 — 只计算 {@code from} 到 {@code to} 的新数据，
     * 不清除已有数据（假设旧数据完好）。
     */
    public void precomputeIncremental(LocalDate from, LocalDate to) {
        claimRunning("预计算");
        startJob("incremental", from, to);
        long t0 = System.currentTimeMillis();
        sectorHeatService.freeze();  // 冻结板块快照 — 批次内因子确定
        progressPhase = "market-ctx";
        try {
            precomputeMarketContext(from, to);

            progressPhase = "factors";
            persistProgress();
            precomputeAllStockFactorsInternal(from, to);

            // Step 3: 技术指标（MACD/RSI/KDJ/Bollinger）—— 与全量同一步骤。
            // 少了这一步，日常增量永远不会补技术指标：重建因子库后 tech_indicators
            // 长期为空，而那 4 个技术因子会按 NEUTRAL(50) 静默参与评分。
            progressPhase = "tech";
            persistProgress();
            techPrecomputeService.precomputeAll(from, to);

            progressPhase = "done";
            persistProgress();
            LOG.info("=== FactorPrecomputeService: incremental done ({}ms) ===", System.currentTimeMillis() - t0);
        } catch (RuntimeException e) {
            jobFailed = true;
            throw e;
        } finally {
            releaseRunningLock();
        }
    }

    /** 复位 running 锁 — 任何异常路径都不允许残留占用（否则后续预计算永久 409）。 */
    private void releaseRunningLock() {
        if (currentJobId != null) {
            persistJob(jobFailed ? JobStore.FAILED : JobStore.DONE, progressPhase);
            currentJobId = null;
        }
        jobFailed = false;
        sectorHeatService.unfreeze();
        factorEngine.setCacheOnly(false);
        PrecomputeGlobals.step("factor").running = false;
        RUNNING.set(false);
    }

    /** 当前进度快照。 */
    public PrecomputeProgress getProgress() {
        if (jobs != null && currentJobId == null) {
            var job = jobs.latest("precompute");
            if (job.isPresent()) {
                var j = job.get();
                var d = j.data();
                String phase = String.valueOf(d.getOrDefault("phase", j.message()));
                int total = ((Number) d.getOrDefault("total", 0)).intValue();
                int done = ((Number) d.getOrDefault("done", 0)).intValue();
                int pct = ((Number) d.getOrDefault("pct", j.percent())).intValue();
                return new PrecomputeProgress(JobStore.RUNNING.equals(j.state()), phase, total, done, pct);
            }
        }
        return new PrecomputeProgress(RUNNING.get(), progressPhase,
            progressTotal, progressDone, progressBatch);
    }

    private void startJob(String mode, LocalDate from, LocalDate to) {
        jobFailed = false;
        currentJobId = "precompute-" + System.currentTimeMillis();
        persistJob(JobStore.RUNNING, mode + " " + from + "→" + to);
    }

    private void persistProgress() {
        if (currentJobId == null) return;
        persistJob(JobStore.RUNNING, progressPhase);
    }

    private void persistJob(String state, String message) {
        if (jobs == null || currentJobId == null) return;
        int pct = progressTotal <= 0 ? progressBatch : Math.min(100, progressDone * 100 / progressTotal);
        var data = new java.util.LinkedHashMap<String, Object>();
        data.put("phase", progressPhase);
        data.put("total", progressTotal);
        data.put("done", progressDone);
        data.put("pct", pct);
        jobs.save(new JobStore.Job(currentJobId, "precompute", state, pct,
            message, data, System.currentTimeMillis(), 0));
    }

    /** CAS 认领全局运行锁；失败方拿到的是响亮的 409 素材。 */
    private static void claimRunning(String what) {
        if (!RUNNING.compareAndSet(false, true)) {
            throw new IllegalStateException(what + "正在运行中，请等待完成后再试");
        }
    }

    /** 预计算是否正在运行（供回测侧判断是否跳过实时补算）。 */
    public static boolean isRunning() { return RUNNING.get(); }

    public record PrecomputeProgress(boolean running, String phase,
                                      int totalStocks, int doneStocks,
                                      int pct) {}

    // ═══════════════════════════════════════════════════════════════
    // 市场上下文（每日一次，与个股无关）
    // ═══════════════════════════════════════════════════════════════

    private void precomputeMarketContext(LocalDate from, LocalDate to) {
        LOG.info("Precomputing market context [{}, {}]...", from, to);
        var tradingDays = collectTradingDays(from, to);
        if (tradingDays.isEmpty()) return;

        // 串行计算（H2 连接池很小，VT 并发会撑爆），收集后一次批量写入。
        // 板块热度按日取历史快照（loadSectorHeat(asOf)）— 修复"最新快照写全部历史日期"的前视。
        var rows = new ArrayList<MarketContextRow>();
        int count = 0;
        for (LocalDate d : tradingDays) {
            try {
                rows.add(computeMarketContext(d, loadSectorHeat(d)));
                count++;
            } catch (Exception e) {
                LOG.warn("Failed to compute market context for {}: {}", d, e.getMessage());
            }
        }
        // 单写方：market_context 只落 market 快照库（与 daily_chunk 同生命周期，可整体重建）。
        // 主库不再建表/写入（2026-08 方案 A）；未注册 market 库（测试/旧装配）时跳过并告警。
        if (marketStore != null) marketStore.upsertMarketContextBatch(rows);
        else LOG.warn("market 库未注册，跳过 market_context 写入（{} 天）", rows.size());
        LOG.info("Market context done: {} trading days", count);
    }

    private MarketContextRow computeMarketContext(LocalDate date,
                                                   Map<String, Double> sectorHeat) {
        var bars = klineStore.queryIndex("000905", Market.CN, KlinePeriod.DAILY,
            date.minusDays(400), date);

        double timingScore = TimingScoreUtil.score(bars);

        double drawdown = 0;
        if (bars != null && !bars.isEmpty()) {
            int n = bars.size();
            double today = bars.get(n - 1).close().doubleValue();
            double max60 = today;
            for (int i = Math.max(0, n - 60); i < n; i++) {
                double v = bars.get(i).close().doubleValue();
                if (v > max60) max60 = v;
            }
            drawdown = max60 > 0 ? (max60 - today) / max60 : 0;
        }

        int regime = 1;
        if (bars != null && bars.size() >= 200) {
            var r = TimingScoreUtil.regime(bars);
            regime = switch (r) {
                case BULL -> 2;
                case BEAR -> 0;
                default  -> 1;
            };
        }

        double benchChange = 0;
        if (bars != null && bars.size() >= 2) {
            int n = bars.size();
            double p1 = bars.get(n - 2).close().doubleValue();
            double p2 = bars.get(n - 1).close().doubleValue();
            benchChange = p1 > 0 ? (p2 - p1) / p1 : 0;
        }

        return new MarketContextRow(date, timingScore, drawdown, regime, benchChange, sectorHeat);
    }

    /** 加载指定日期的板块热度（asOf 历史快照；无历史时 getHeatMapAsOf 回退最新）。 */
    private Map<String, Double> loadSectorHeat(LocalDate asOf) {
        try {
            var heatMap = sectorHeatService.getHeatMapAsOf(asOf);
            @SuppressWarnings("unchecked")
            var sectors = (List<Map<String, Object>>) heatMap.get("sectors");
            if (sectors != null) {
                var result = new HashMap<String, Double>();
                for (var s : sectors) {
                    result.put((String) s.get("name"),
                        ((Number) s.getOrDefault("changePct", 0.0)).doubleValue());
                }
                return result;
            }
        } catch (Exception e) {
            LOG.debug("loadSectorHeat failed for {}: {}", asOf, e.getMessage());
        }
        return Map.of();
    }

    // ═══════════════════════════════════════════════════════════════
    // 全市场股票因子（虚拟线程并发）
    // ═══════════════════════════════════════════════════════════════

    /**
     * 全市场股票因子并发计算。
     *
     * <p>流程：
     * <ol>
     *   <li>获取全部 A 股代码列表（~5534 只）</li>
     *   <li>每只股票提交一个 VT，调用 {@link #computeStock} 批量计算</li>
     *   <li>每 200 只股票算完打一次进度日志</li>
     *   <li>全部 VT 完成后，一次性写入 H2（减少事务开销）</li>
     * </ol>
     */
    /** 内部实现 — 假定调用方已持有 running 锁（precomputeAll / precomputeIncremental 复用）。 */
    private void precomputeAllStockFactorsInternal(LocalDate from, LocalDate to) {
        progressPhase = "market-ctx";
        precomputeMarketContext(from, to);
        progressPhase = "factors";
        factorEngine.setCacheOnly(true);  // 预计算只用本地缓存，不拉实时 API
        var allCodes = stockInfoIndex.allCnCodes();
        var tradingDays = collectTradingDays(from, to);
        progressTotal = allCodes.size();
        progressDone = 0;
        LOG.info("Precomputing factors for {} stocks across {} trading days [{}, {}]...",
            allCodes.size(), tradingDays.size(), from, to);

        var doneCounter = new AtomicInteger(0);

        // 边算边写：结果经有界队列交给单 writer 线程批量落盘。
        // 旧实现把全部行驻留内存（384天≈12GB、954天≈30GB+）→ OOM/GC 悬崖；
        // 新实现内存占用 O(批次)，且计算与写入流水线并行。
        var queue = new LinkedBlockingQueue<StockResult>(32);
        var writerCount = new AtomicLong(0);
        var writerError = new java.util.concurrent.atomic.AtomicReference<String>();
        var writer = Thread.ofPlatform().name("pref-writer").daemon(true).start(() -> {
            var factorBatch = new ArrayList<FactorRow>();
            // 快照行按日期聚合，全量驻留内存（7.5M 行 ≈ 1GB），
            // 全部股票算完后一次性写 chunk —— 历史缺陷：分批 MERGE 覆盖同一日期
            // 会丢掉前批行（928/954 天 chunk <1000 行），必须最后整体写
            var chunkAccum = new HashMap<LocalDate, ArrayList<SnapshotRow>>();
            try {
                while (true) {
                    StockResult r = queue.take();
                    if (r == POISON) break;
                    factorBatch.addAll(r.factors());
                    if (factorBatch.size() >= WRITE_BATCH_SIZE) {
                        store.upsertFactorsBatch(factorBatch);
                        factorBatch.clear();
                    }
                    for (var row : r.snapshots) {
                        chunkAccum.computeIfAbsent(row.asOf(), k -> new ArrayList<>(4096)).add(row);
                    }
                    writerCount.addAndGet(r.factors().size() + r.snapshots.size());
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (Throwable t) {
                // 写入失败必须 fail-fast：否则生产者永久阻塞在队列上，主线程 join 永不返回
                writerError.set(t.getMessage());
                LOG.error("预计算 writer 线程失败: {}", t.getMessage(), t);
            } finally {
                // 尾部残余批次（upsert*Batch 内部有 SQLException 逐条回退，不会抛出）
                try {
                    if (!factorBatch.isEmpty()) store.upsertFactorsBatch(factorBatch);
                    writeChunks(chunkAccum);
                } catch (Throwable t) {
                    if (writerError.get() == null) {
                        writerError.set(t.getMessage());
                        LOG.error("预计算 writer 收尾失败: {}", t.getMessage(), t);
                    }
                }
            }
        });

        // 预加载全市场基本面数据（串行查 H2，避免 5534 个 VT 并发撑爆连接池）
        LOG.info("Pre-loading fundamental data for {} stocks...", allCodes.size());
        var fundCache = new ConcurrentHashMap<String, List<String>>();
        var lastDate = tradingDays.get(tradingDays.size() - 1);
        for (int i = 0; i < allCodes.size(); i++) {
            String code = allCodes.get(i);
            try {
                var lines = finDataStore.queryHistory(code, lastDate, 90, 32);
                if (!lines.isEmpty()) fundCache.put(code, lines);
            } catch (Exception e) {
                LOG.debug("No fund data for {}: {}", code, e.getMessage());
            }
            if (i % 500 == 0 && i > 0) {
                LOG.info("  loaded {}/{} fundamentals", i, allCodes.size());
            }
        }
        LOG.info("Fundamental data loaded: {} stocks with data", fundCache.size());

        // 一致预期 + 融资融券：与基本面同批预加载（逐日采集文件，避免 VT 并发读文件）
        var consensusPreload = new ConcurrentHashMap<String, List<Snapshot>>();
        var marginPreload = new ConcurrentHashMap<String, List<MarginRecord>>();
        var valuationPreload = new ConcurrentHashMap<String, List<ValuationRecord>>();
        for (int i = 0; i < allCodes.size(); i++) {
            String code = allCodes.get(i);
            try {
                var snaps = consensusCache.querySnapshots(code, lastDate);
                if (!snaps.isEmpty()) consensusPreload.put(code, snaps);
            } catch (Exception e) { LOG.debug("No consensus for {}: {}", code, e.getMessage()); }
            try {
                var rows = marginCache.query(code, lastDate);
                if (!rows.isEmpty()) marginPreload.put(code, rows);
            } catch (Exception e) { LOG.debug("No margin for {}: {}", code, e.getMessage()); }
            try {
                var rows = valuationCache.query(code, lastDate);
                if (!rows.isEmpty()) valuationPreload.put(code, rows);
            } catch (Exception e) { LOG.debug("No valuation for {}: {}", code, e.getMessage()); }
            if (i % 500 == 0 && i > 0) LOG.info("  loaded {}/{} consensus+margin", i, allCodes.size());
        }
        LOG.info("Consensus+margin loaded: {} / {} stocks", consensusPreload.size(), marginPreload.size());

        final var consensusCacheMap = consensusPreload;
        final var marginCacheMap = marginPreload;
        final var valuationCacheMap = valuationPreload;

        // VT 并行，信号量限流避免 H2 连接池耗尽
        int concurrency = Math.max(4, Runtime.getRuntime().availableProcessors() * 2);
        var sem = new java.util.concurrent.Semaphore(concurrency);
        try (var executor = Executors.newThreadPerTaskExecutor(
                Thread.ofVirtual().name("pref-", 0).factory())) {

            var futures = new ArrayList<CompletableFuture<Void>>(allCodes.size());
            for (String code : allCodes) {
                String taskCode = code;
                futures.add(CompletableFuture.runAsync(() -> {
                    try { sem.acquire(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); return; }
                    try {
                    Thread.currentThread().setName("pref-" + taskCode);
                    var result = computeStock(taskCode, tradingDays, fundCache.get(taskCode),
                        consensusCacheMap.get(taskCode), marginCacheMap.get(taskCode),
                        valuationCacheMap.get(taskCode));
                    try {
                        // 队列满时背压（writer 慢则计算端阻塞，内存不会堆积）；
                        // writer 失败时不再阻塞，直接放弃本股结果，让主线程尽快收尾报错
                        while (!queue.offer(result, 2, TimeUnit.SECONDS)) {
                            if (writerError.get() != null) return;
                        }
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    int done = doneCounter.incrementAndGet();
                    if (done % 100 == 0 || done == progressTotal) {
                        progressDone = done;
                        progressBatch = done * 100 / progressTotal;
                        persistProgress();
                        LOG.info("  progress: {}/{} ({}%)", done, progressTotal, progressBatch);
                    }
                    } finally { sem.release(); }
                }, executor).exceptionally(ex -> {
                    // 许可只在任务体内 finally 释放 — 这里再 release 会在失败风暴中
                    // 不断加宽并发闸，把要保护的连接池打穿（历史缺陷复发通道）。
                    LOG.warn("Failed to precompute {}: {}", code, ex.getMessage());
                    return null;
                }));
            }

            // 等全部跑完
            for (var f : futures) f.join();
            progressDone = progressTotal;
            progressBatch = 100;
            LOG.info("  progress: {}/{} (100%)", progressTotal, progressTotal);
        }

        // 全部计算完成 → 通知 writer 收尾并等待落盘完成
        try {
            while (!queue.offer(POISON, 2, TimeUnit.SECONDS)) {
                if (writerError.get() != null) break;
            }
            writer.join(30_000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            LOG.warn("precompute interrupted while flushing writer: {}", e.getMessage());
        }
        LOG.info("H2 write done ({} rows, streaming)", writerCount.get());
        if (writerError.get() != null) {
            throw new IllegalStateException("预计算写入失败: " + writerError.get());
        }
    }

    /** 一个股票在批次中的计算结果：因子行 + 每日快照行。 */
    private record StockResult(List<FactorRow> factors,
                               List<SnapshotRow> snapshots) {}

    /** 把按日期聚合的全量快照行一次性写入 market 库的 daily_chunk（每日期一个 BLOB）。 */
    private void writeChunks(Map<LocalDate, ArrayList<SnapshotRow>> pending) {
        if (pending.isEmpty()) return;
        if (marketStore == null) {
            pending.clear();
            return;
        }
        var dates = new ArrayList<>(pending.keySet());
        dates.sort(LocalDate::compareTo);
        long totalRows = 0;
        for (var rows : pending.values()) totalRows += rows.size();
        for (var d : dates) {
            var rows = pending.get(d);
            try {
                marketStore.upsertDailyChunk(d, rows);
            } catch (Exception ex) {
                LOG.warn("flush daily chunk failed {} ({} rows): {}",
                    d, rows.size(), ex.getMessage());
            }
        }
        pending.clear();
        LOG.info("daily chunks written: {} days, {} rows", dates.size(), totalRows);
    }

    /**
     * 单股票批量计算 — 一只股票在所有交易日范围内的因子 + 每日元信息。
     *
     * <p>流程：
     * <ol>
     *   <li>查 K 线覆盖范围，筛选实际可算的交易日</li>
     *   <li>调用 {@link FactorEngine#computeBatch} — 一次 IO 加载全量 K 线 + 基本面，
     *       然后在内存中逐日切片计算 40+ 因子强度</li>
     *   <li>对每个交易日判断 ST/可交易/流动性，生成元信息行</li>
     * </ol>
     *
     * <p>不触发网络请求（只读本地缓存），适合 VT 全量并发。
     */
    private StockResult computeStock(String code, List<LocalDate> tradingDays,
                                      List<String> preloadedFunds,
                                      List<Snapshot> consensus,
                                      List<MarginRecord> margin,
                                      List<ValuationRecord> valuation) {
        var earliestOpt = klineStore.earliestDate(code, Market.CN, KlinePeriod.DAILY);
        var latestOpt = klineStore.latestDate(code, Market.CN, KlinePeriod.DAILY);
        if (earliestOpt.isEmpty() || latestOpt.isEmpty())
            return new StockResult(List.of(), List.of());

        LocalDate stockFrom = earliestOpt.get();
        LocalDate stockTo = latestOpt.get();
        var identity = stockInfoIndex.getIdentity(code);
        if (identity == null) return new StockResult(List.of(), List.of());

        // 筛选该股票的实际交易日
        var actualDays = new ArrayList<LocalDate>();
        for (LocalDate d : tradingDays) {
            if (!d.isBefore(stockFrom) && !d.isAfter(stockTo)) actualDays.add(d);
        }
        if (actualDays.isEmpty()) return new StockResult(List.of(), List.of());

        // 一次加载该股票 K 线：回看 500 天（因子窗口上限 250 根×2 日历日）+ 覆盖全部实际交易日，
        // 避免加载文件全量历史（10 年 ≈ 2400 根 vs 回测窗口 ≈ 900 根）
        LocalDate loadFrom = actualDays.get(0).minusDays(500);
        if (loadFrom.isBefore(stockFrom)) loadFrom = stockFrom;
        List<KLineBar> allBars;
        try {
            allBars = klineStore.query(code, Market.CN, KlinePeriod.DAILY, loadFrom, stockTo);
        } catch (Exception e) {
            LOG.debug("Failed to load K-line for {}: {}", code, e.getMessage());
            return new StockResult(List.of(), List.of());
        }
        if (allBars == null || allBars.isEmpty()) return new StockResult(List.of(), List.of());

        // 批量计算因子（复用已加载 K 线，避免二次 IO；filterBarsUpTo 按日截断，无前视）
        var batchResults = factorEngine.computeBatch(identity, actualDays, preloadedFunds, allBars,
            consensus, margin, valuation);

        // 日期→K 线映射（同一份 K 线，快照行取 OHLCV/成交额，零二次 IO）
        var barByDate = new HashMap<LocalDate, KLineBar>(allBars.size());
        for (var b : allBars) {
            barByDate.put(b.date(), b);
        }

        String stockName = identity.name();
        boolean nameIsSt = UniverseFilter.defaultFilter().isStStock(stockName);

        var factorRows = new ArrayList<FactorRow>();
        var snapshotRows = new ArrayList<SnapshotRow>();

        for (LocalDate d : actualDays) {
            try {
                // ── 因子（已从批量结果取） ──
                var sf = batchResults.get(d);
                if (sf != null && sf.available() >= 3) {
                    var map = new HashMap<String, Double>();
                    for (Factor f : Factor.values()) {
                        if (sf.has(f)) map.put(f.name(), sf.get(f));
                    }
                    factorRows.add(new FactorRow(code, d, map, sf.available()));
                }

                // ── 每日快照（内存二分判断，不再重读 K 线文件） ──
                boolean tradeable = isTradeable(stockName, d, allBars);
                boolean liquid = isLiquid(d, allBars);
                var bar = barByDate.get(d);
                if (bar != null) {
                    snapshotRows.add(new SnapshotRow(code, d,
                        nameIsSt, tradeable, liquid,
                        bar.close().doubleValue(), bar.open().doubleValue(),
                        bar.high().doubleValue(), bar.low().doubleValue(),
                        bar.volume(),
                        bar.amount() != null ? bar.amount().doubleValue() : 0));
                }

            } catch (Exception e) {
                LOG.debug("computeStock {}@{}: {}", code, d, e.getMessage());
            }
        }
        return new StockResult(factorRows, snapshotRows);
    }

    // ═══════════════════════════════════════════════════════════════
    // 工具
    // ═══════════════════════════════════════════════════════════════

    /** 是否可交易: 非ST 且 上市≥60天（近365日历日内 K 线 ≥60 根）。内存版，复用已加载 bars，零文件 IO。 */
    private boolean isTradeable(String name, LocalDate asOf, List<KLineBar> bars) {
        if (UniverseFilter.defaultFilter().isStStock(name)) return false;
        return countBarsInRange(bars, asOf.minusDays(365), asOf) >= 60;
    }

    /** 流动性门槛: 近20日均成交额 > 1000万。内存版，复用已加载 bars，零文件 IO。 */
    private boolean isLiquid(LocalDate asOf, List<KLineBar> bars) {
        int lo = lowerBound(bars, asOf.minusDays(40));
        int hi = upperBound(bars, asOf);
        int count = hi - lo;
        if (count < 20) return false;
        double sum = 0; int n = 0;
        for (int i = hi - 20; i < hi; i++) {
            BigDecimal amount = bars.get(i).amount();
            double a = amount != null ? amount.doubleValue() : 0;
            if (a > 0) { sum += a; n++; }
        }
        return n >= 10 && sum / n > 10_000_000;
    }

    /** bars（须按日期升序）中日期落在 [from, to] 内的数量。O(log n)。 */
    private static int countBarsInRange(List<KLineBar> bars, LocalDate from, LocalDate to) {
        return Math.max(0, upperBound(bars, to) - lowerBound(bars, from));
    }

    /** 第一个 date >= d 的索引（bars 须按日期升序）。 */
    private static int lowerBound(List<KLineBar> bars, LocalDate d) {
        int lo = 0, hi = bars.size();
        while (lo < hi) {
            int mid = (lo + hi) >>> 1;
            if (bars.get(mid).date().isBefore(d)) lo = mid + 1; else hi = mid;
        }
        return lo;
    }

    /** 第一个 date > d 的索引（bars 须按日期升序）。 */
    private static int upperBound(List<KLineBar> bars, LocalDate d) {
        int lo = 0, hi = bars.size();
        while (lo < hi) {
            int mid = (lo + hi) >>> 1;
            if (!bars.get(mid).date().isAfter(d)) lo = mid + 1; else hi = mid;
        }
        return lo;
    }

    /** 收集日期范围内的所有交易日。 */
    private List<LocalDate> collectTradingDays(LocalDate from, LocalDate to) {
        var days = new ArrayList<LocalDate>();
        LocalDate d = from;
        while (!d.isAfter(to)) {
            if (TradingCalendar.isTradingDay(d, Market.CN)) {
                days.add(d);
            }
            d = d.plusDays(1);
        }
        return days;
    }

    /** 获取预计算覆盖范围。 */
    public PrecomputeStatus getStatus() {
        var dates = store.availableDates();
        long total = store.totalFactorCount();
        return new PrecomputeStatus(
            dates.isEmpty() ? null : dates.get(0),
            dates.isEmpty() ? null : dates.get(dates.size() - 1),
            dates.size(),
            total);
    }

    public record PrecomputeStatus(
            LocalDate earliestDate,
            LocalDate latestDate,
            int tradingDays,
            long totalFactorRows) {}

    // ═══════════════════════════════════════════════════════════════
    // 增量同步 — 数据管线内部联动（L1 采集 → L2 预计算）
    // ═══════════════════════════════════════════════════════════════

    /**
     * 增量同步：检测 L1→L2 缺口，触发增量预计算。
     *
     * <h3>数据层级</h3>
     * <ul>
     *   <li><b>L1</b> — 基础数据：K 线文件 ({@code kline/CN/*.bin})，
     *       由 {@code DataCollector} 每日 15:30 从外部 API 采集。</li>
     *   <li><b>L2</b> — 预计算数据：{@code precomputed_factors} H2 表，
     *       由本类的 {@link #precomputeIncremental} 从 L1 纯数学变换得出。</li>
     * </ul>
     *
     * <h3>缺口检测</h3>
     * <ol>
     *   <li>查 {@code precomputed_factors} 的 {@code MAX(as_of)} → L2 边界</li>
     *   <li>遍历全量 A 股 K 线文件尾部 4 字节 → L1 边界（O(5500) 次 4-byte 读，~50ms）</li>
     *   <li>L1 > L2 → 存在缺口，L2+1 天到 L1 为待补范围</li>
     * </ol>
     *
     * <h3>初始化 vs 增量</h3>
     * L2 为空时不自动触发全量预计算（那是另一条路径：{@code POST /api/precompute/factor}）。
     * 本方法只负责"L2 已有数据，追上 L1 进度"的增量场景。
     *
     * <p>同步执行（不额外开线程），调用者应放在合适的上下文里（如 15:30 collect 任务末尾）。
     *
     * @return 同步结果，包含是否执行、起止日期、描述信息
     */
    public SyncResult sync() {
        // ── Step 1: L2 边界 — precomputed_factors 最新日期 ──
        var l2Latest = store.latestAvailableDate();
        if (l2Latest.isEmpty()) {
            return new SyncResult(false, null, null,
                "L2 预计算数据为空，请先执行初始化（POST /api/precompute/factor）");
        }

        // ── Step 2: L1 边界 — 全量 A 股 K 线文件最新日期（只读文件尾部 4 字节，极快） ──
        var allCodes = stockInfoIndex.allCnCodes();
        LocalDate l1Latest = null;
        for (String code : allCodes) {
            var d = klineStore.latestDate(code, Market.CN, KlinePeriod.DAILY);
            if (d.isPresent() && (l1Latest == null || d.get().isAfter(l1Latest))) {
                l1Latest = d.get();
            }
        }
        if (l1Latest == null) {
            return new SyncResult(false, null, null, "L1 K 线数据为空，请先采集基础数据");
        }

        // ── Step 3: 对比 — L1 > L2 说明有缺口，L2+1 到 L1 需要补算 ──
        if (!l1Latest.isAfter(l2Latest.get())) {
            return new SyncResult(false, null, null, "已是最新 (L1=" + l1Latest + ", L2=" + l2Latest.get() + ")");
        }

        LocalDate from = l2Latest.get().plusDays(1);
        LocalDate to = l1Latest;

        // ── Step 4: 触发增量预计算 — 方言无关 upsert 幂等覆盖，无需先删 ──
        LOG.info("L1→L2 gap detected: [{}, {}], syncing...", from, to);
        try {
            precomputeIncremental(from, to);
            LOG.info("L1→L2 sync done: [{}, {}]", from, to);
            return new SyncResult(true, from, to, "同步完成");
        } catch (Exception e) {
            LOG.error("L1→L2 sync failed: [{}, {}] — {}", from, to, e.getMessage(), e);
            return new SyncResult(false, from, to, "同步失败: " + e.getMessage());
        }
    }

    /**
     * 增量同步结果。
     * @param synced  是否实际执行了预计算
     * @param from    补算起始日期（synced=false 时为 null）
     * @param to      补算截止日期（synced=false 时为 null）
     * @param message 描述信息（已是最新 / 同步完成 / 错误原因） */
    public record SyncResult(boolean synced, LocalDate from, LocalDate to, String message) {}
}
