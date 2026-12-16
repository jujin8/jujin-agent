package com.jujin.agent.quant.precompute;

import com.jujin.agent.storage.Market;
import com.jujin.agent.market.port.StockCatalogPort;
import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.LocalDate;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import com.jujin.agent.quant.factor.Factor;
import com.jujin.agent.quant.factor.FactorEngine;
import com.jujin.agent.quant.factor.SectorHeatService;
import com.jujin.agent.quant.factor.TechPrecomputeService;
import com.jujin.agent.quant.factor.PrecomputeGlobals;
import com.jujin.agent.runtime.job.JobStore;
import com.jujin.agent.runtime.job.JobStoreSubmissionPort;
import com.jujin.agent.storage.port.FactorWriteSessionPort;
import com.jujin.agent.storage.model.KlinePeriod;
import com.jujin.agent.storage.port.FactorRow;
import com.jujin.agent.storage.port.KlineReadPort;
import com.jujin.agent.config.StoragePaths;
import com.jujin.agent.storage.port.CaliberPort;
import com.jujin.agent.storage.port.FactorCaliber;
import com.jujin.agent.storage.port.QuoteUnits;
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
 * 每只股票一个虚拟线程（信号量限流，避免 H2 连接池耗尽），结果经有界队列交给
 * 单 writer 线程：因子按 5000 行一批落盘，快照按日期聚合后整体写 chunk。
 *
 * <h3>本类的分工</h3>
 * 这里只做<b>编排</b>（顺序、并发、失败传播）。具体工作分给：
 * <ul>
 *   <li>{@link PrecomputeReadinessProbe} — 数据就绪与跳过的因子</li>
 *   <li>{@link MarketContextPrecomputer} — 每日市场上下文</li>
 *   <li>{@link StockFactorCalculator} — 单只股票的因子 + 每日快照</li>
 *   <li>{@link FactorRowWriter} — 边算边写（批写因子、按日聚合快照）</li>
 *   <li>{@link PrecomputeJobProgress} — 全局运行锁与进度</li>
 * </ul>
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

    // ── 协作对象（本类只做编排）──
    /** 运行锁 + 进度快照（外部轮询看的就是它）。 */
    private final PrecomputeJobProgress tracker;
    /** 就绪探针：这次跑会不会缺数据、哪些因子会被跳过。 */
    private final PrecomputeReadinessProbe readiness;

    private final FactorEngine factorEngine;
    private final StockCatalogPort stockInfoIndex;
    private final KlineReadPort klineStore;
    private final FundamentalPort finDataStore;
    private final FactorStorePort store;
    private final CaliberPort caliberStore;
    private final MarketSnapshotPort marketStore;
    private final SectorHeatService sectorHeatService;
    private final MarketContextPrecomputer marketContext;
    private final StockFactorCalculator calculator;
    private final TechPrecomputeService techPrecomputeService;
    private final ConsensusPort consensusCache;
    private final MarginPort marginCache;
    private final ValuationPort valuationCache;
    private final JobStore jobs;
    private final JobStoreSubmissionPort submissions;
    private final FactorWriteSessionPort factorWriteSessions;

    public FactorPrecomputeService(FactorEngine factorEngine,
                                    StockCatalogPort stockInfoIndex,
                                    KlineReadPort klineStore,
                                    FundamentalPort finDataStore,
                                    FactorStorePort store,
                                    CaliberPort caliberStore,
                                    MarketSnapshotPort marketStore,
                                    SectorHeatService sectorHeatService,
                                    TechPrecomputeService techPrecomputeService,
                                    ConsensusPort consensusCache,
                                    MarginPort marginCache,
                                    ValuationPort valuationCache,
                                    JobStore jobs) {
        this(factorEngine, stockInfoIndex, klineStore, finDataStore, store, caliberStore,
            marketStore, sectorHeatService, techPrecomputeService, consensusCache,
            marginCache, valuationCache, jobs, JobStoreSubmissionPort.INLINE,
            FactorWriteSessionPort.INLINE);
    }

    public FactorPrecomputeService(
                                    FactorEngine factorEngine,
                                    StockCatalogPort stockInfoIndex,
                                    KlineReadPort klineStore,
                                    FundamentalPort finDataStore,
                                    FactorStorePort store,
                                    CaliberPort caliberStore,
                                    MarketSnapshotPort marketStore,
                                    SectorHeatService sectorHeatService,
                                    TechPrecomputeService techPrecomputeService,
                                    ConsensusPort consensusCache,
                                    MarginPort marginCache,
                                    ValuationPort valuationCache,
                                    JobStore jobs,
                                    JobStoreSubmissionPort submissions) {
        this(factorEngine, stockInfoIndex, klineStore, finDataStore, store, caliberStore,
            marketStore, sectorHeatService, techPrecomputeService, consensusCache,
            marginCache, valuationCache, jobs, submissions, FactorWriteSessionPort.INLINE);
    }

    @Inject
    public FactorPrecomputeService(FactorEngine factorEngine,
                                    StockCatalogPort stockInfoIndex,
                                    KlineReadPort klineStore,
                                    FundamentalPort finDataStore,
                                    FactorStorePort store,
                                    CaliberPort caliberStore,
                                    MarketSnapshotPort marketStore,
                                    SectorHeatService sectorHeatService,
                                    TechPrecomputeService techPrecomputeService,
                                    ConsensusPort consensusCache,
                                    MarginPort marginCache,
                                    ValuationPort valuationCache,
                                    JobStore jobs,
                                    JobStoreSubmissionPort submissions,
                                    FactorWriteSessionPort factorWriteSessions) {
        this.factorEngine = factorEngine;
        this.stockInfoIndex = stockInfoIndex;
        this.klineStore = klineStore;
        this.finDataStore = finDataStore;
        this.store = store;
        this.caliberStore = caliberStore;
        this.marketStore = marketStore;
        this.sectorHeatService = sectorHeatService;
        this.marketContext = new MarketContextPrecomputer(klineStore, marketStore, sectorHeatService);
        this.calculator = new StockFactorCalculator(klineStore, stockInfoIndex, factorEngine);
        this.techPrecomputeService = techPrecomputeService;
        this.consensusCache = consensusCache;
        this.marginCache = marginCache;
        this.valuationCache = valuationCache;
        this.jobs = jobs;
        this.submissions = submissions == null ? JobStoreSubmissionPort.INLINE : submissions;
        this.factorWriteSessions = factorWriteSessions == null
            ? FactorWriteSessionPort.INLINE : factorWriteSessions;
        this.tracker = new PrecomputeJobProgress(jobs);
        this.readiness = new PrecomputeReadinessProbe(stockInfoIndex, klineStore, finDataStore);
    }

    // ═══════════════════════════════════════════════════════════════
    // 主入口
    // ═══════════════════════════════════════════════════════════════

    /** 预计算前检查基础数据就绪状态（实现见 {@link PrecomputeReadinessProbe}）。 */
    public PrecomputeReadinessReport checkReadiness(LocalDate from, LocalDate to) {
        return readiness.check(from, to);
    }

    /** cloud/调度入口：把全量预计算写成 durable job；local 回退后台线程。 */
    public JobStore.Job submitAll(String accountId, LocalDate from, LocalDate to) {
        return submit("all", accountId, from, to);
    }

    /** cloud/调度入口：把增量预计算写成 durable job。 */
    public JobStore.Job submitIncremental(String accountId, LocalDate from, LocalDate to) {
        return submit("incremental", accountId, from, to);
    }

    private JobStore.Job submit(String mode, String accountId, LocalDate from, LocalDate to) {
        if (isRunning() || (jobs != null && jobs.running("precompute").isPresent())) {
            throw new IllegalStateException("预计算正在运行中，请等待完成后再试");
        }
        String jobId = "precompute-" + System.currentTimeMillis();
        var data = new LinkedHashMap<String, Object>();
        data.put("phase", "queued");
        data.put("total", 0);
        data.put("done", 0);
        data.put("pct", 0);
        data.put("from", from.toString());
        data.put("to", to.toString());
        var job = new JobStore.Job(jobId, "precompute", JobStore.RUNNING, 0, "queued",
            data, System.currentTimeMillis(), 0);

        if (submissions.durable()) {
            submissions.submit(new JobStoreSubmissionPort.Submission(job,
                accountId == null ? "system" : accountId,
                Map.of("mode", mode, "from", from.toString(), "to", to.toString())));
            return job;
        }

        Thread.ofVirtual().name("precompute-" + jobId).start(() ->
            executeQueued(jobId, mode, from, to));
        return job;
    }

    /** durable runner 执行 precompute job；mode = all|incremental（当前 cloud runner 尚未注册该 handler）。 */
    public void executeQueued(String jobId, String mode, LocalDate from, LocalDate to) {
        tracker.useNextJobId(jobId);
        var session = factorWriteSessions.begin("precompute-" + jobId);
        try {
            if ("all".equalsIgnoreCase(mode)) {
                precomputeAll(from, to, session);
            } else if ("incremental".equalsIgnoreCase(mode)) {
                precomputeIncremental(from, to, session);
            } else {
                throw new IllegalArgumentException("未知 precompute mode: " + mode);
            }
            session.commit();
        } catch (RuntimeException e) {
            session.fail(e);
            markFailedIfActive(jobId, e.toString());
            throw e;
        } finally {
            // start() 正常情况下会消费 nextJobId；claim/前置守卫失败时也清掉，
            // 避免下一次提交误用上一条 queue 的 id。
            tracker.clearNextJobId();
        }
    }

    public void markFailedIfActive(String jobId, String reason) {
        if (jobs == null || jobId == null) return;
        var current = jobs.get(jobId).orElse(null);
        if (current != null && current.terminal()) return;
        var data = current == null ? Map.<String, Object>of("phase", "failed")
            : current.data();
        jobs.save(new JobStore.Job(jobId, "precompute", JobStore.FAILED, 0,
            reason, data, System.currentTimeMillis(), 0));
    }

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
    public void precomputeAll(LocalDate from, LocalDate to) {
        precomputeAll(from, to, FactorWriteSessionPort.INLINE_SESSION);
    }

    private void precomputeAll(LocalDate from, LocalDate to,
                               FactorWriteSessionPort.Session session) {
        // 上游口径守卫：quote 侧没确认万元就不能算因子，更不能把结果标成"当前口径"。
        requireQuoteWan();

        // 口径过期（例如成交额元→万元迁移后）：旧因子不能继续用 —— 清库后从最早历史全量重算。
        String caliber = caliberStore == null
            ? FactorCaliber.CURRENT : caliberStore.caliber(StoragePaths.DB_FACTOR, FactorCaliber.KEY);
        boolean stale = FactorCaliber.isStale(caliber);

        // **先抢运行锁再清库**：并发时后到者必须原样退出；先 truncate 再报"正在运行"
        // 会把正在跑的那一批依赖的数据清掉。
        tracker.claim("预计算");
        try {
            if (stale) {
                LOG.warn("因子口径过期（{} ≠ {}）：清空 factor.db 并从 1990-01-01 全量重算",
                    caliber, FactorCaliber.CURRENT);
                store.truncateAll();
                from = LocalDate.of(1990, 1, 1);
            }
            tracker.start("all", from, to);
            long t0 = System.currentTimeMillis();
            LOG.info("=== FactorPrecomputeService: precomputing [{}, {}] ===", from, to);

            sectorHeatService.freeze();  // 冻结板块快照 — 批次内因子确定

            // 就绪检查（不阻断，只报告）
            var report = checkReadiness(from, to);
            if (!report.ready()) {
                LOG.warn("预计算数据就绪检查未通过，以下因子将跳过:");
                report.skippedFactors().forEach((name, _skip) -> LOG.warn("  - {}", name));
                for (String issue : report.issues()) LOG.warn("  {}", issue);
            }

            // Step 1: 预计算每日市场上下文 — 基准指数择时分+回撤+趋势+板块热度
            // 全市场共一份，每日期独立 VT 并发，结果汇总后写入 H2
            tracker.phase("market-ctx");
            tracker.persistProgress();
            marketContext.precompute(from, to);

            // Step 2: 预计算全市场股票因子 — 每只股票一个 VT，5534 只同时提交
            // 因子用 FactorEngine.computeBatch() 一次加载全量 K 线，内存逐日切片算
            tracker.phase("factors");
            tracker.persistProgress();
            precomputeAllStockFactorsInternal(from, to, session);

            // Step 3: 技术指标预计算（MACD/RSI/KDJ/Bollinger），独立于策略因子
            // 只依赖 K 线 OHLCV，不依赖策略权重
            tracker.phase("tech");
            tracker.persistProgress();
            techPrecomputeService.precomputeAll(from, to, session);

            long elapsed = System.currentTimeMillis() - t0;
            long count = store.totalFactorCount();
            if (caliberStore != null) {
                // 写 CURRENT = 宣称"这批因子与当前行情口径一致"。quote 侧没有万元标记时
                // 绝不能写 —— 否则迁移失败/半完成的库会被永久当成最新口径。
                String quoteUnits = caliberStore.caliber(StoragePaths.DB_QUOTE, QuoteUnits.KEY);
                if (QuoteUnits.isWan(quoteUnits)) {
                    caliberStore.putCaliber(StoragePaths.DB_FACTOR, FactorCaliber.KEY,
                        FactorCaliber.CURRENT);
                } else {
                    LOG.error("quote 成交额标记不是 {}（amount_unit={}）：本次预计算结果**不写回**"
                            + "当前口径，等待修复后重跑（宁可保持过期，也不能掩盖口径错误）",
                        QuoteUnits.WAN, quoteUnits);
                }
            }
            tracker.phase("done");
            tracker.persistProgress();
            LOG.info("=== FactorPrecomputeService: done ({} rows, {}ms) ===", count, elapsed);
        } catch (RuntimeException e) {
            tracker.fail();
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
        precomputeIncremental(from, to, FactorWriteSessionPort.INLINE_SESSION);
    }

    private void precomputeIncremental(LocalDate from, LocalDate to,
                                       FactorWriteSessionPort.Session session) {
        // 纵深防御：增量同样要求 quote 已确认万元口径（调用方可能绕过 precomputeAll 的守卫）。
        requireQuoteWan();
        String caliber = caliberStore == null
            ? FactorCaliber.CURRENT : caliberStore.caliber(StoragePaths.DB_FACTOR, FactorCaliber.KEY);
        if (FactorCaliber.isStale(caliber)) {
            throw new IllegalStateException(
                "因子口径已过期（" + caliber + "），不允许增量：请执行一次全量预计算（会清库重算）。");
        }
        tracker.claim("预计算");
        long t0 = System.currentTimeMillis();
        try {
            // start/freeze 也可能抛（JobStore 落盘失败/快照读取失败），必须在 try 内，
            // 否则 releaseRunningLock 永远不执行、全局运行锁永久占用。
            tracker.start("incremental", from, to);
            sectorHeatService.freeze();  // 冻结板块快照 — 批次内因子确定
            tracker.phase("market-ctx");
            marketContext.precompute(from, to);

            tracker.phase("factors");
            tracker.persistProgress();
            precomputeAllStockFactorsInternal(from, to, session);

            // Step 3: 技术指标（MACD/RSI/KDJ/Bollinger）—— 与全量同一步骤。
            // 少了这一步，日常增量永远不会补技术指标：重建因子库后 tech_indicators
            // 长期为空，而那 4 个技术因子会按 NEUTRAL(50) 静默参与评分。
            tracker.phase("tech");
            tracker.persistProgress();
            techPrecomputeService.precomputeAll(from, to, session);

            tracker.phase("done");
            tracker.persistProgress();
            LOG.info("=== FactorPrecomputeService: incremental done ({}ms) ===", System.currentTimeMillis() - t0);
        } catch (RuntimeException e) {
            tracker.fail();
            throw e;
        } finally {
            releaseRunningLock();
        }
    }

    /**
     * 上游口径守卫：quote.db 必须确认成交额为万元（V101 写下的自证标记）才允许预计算。
     *
     * <p>没有标记时**在清库之前**就失败：否则会先清掉 factor.db、算完再发现不能
     * 写 CURRENT，白白丢数据且下一轮还会重算。
     */
    private void requireQuoteWan() {
        if (caliberStore == null) return;
        String units = caliberStore.caliber(StoragePaths.DB_QUOTE, QuoteUnits.KEY);
        if (!QuoteUnits.isWan(units)) {
            throw new IllegalStateException("quote 成交额单位未确认（amount_unit=" + units
                + "，期望 " + QuoteUnits.WAN + "）：拒绝预计算与写口径标记。"
                + "请先确认 quote.db 已应用 V101（元→万元）且带自证标记");
        }
    }

    /** 复位 running 锁 — 任何异常路径都不允许残留占用（否则后续预计算永久 409）。 */
    private void releaseRunningLock() {
        try {
            tracker.finish();
        } catch (RuntimeException e) {
            LOG.warn("预计算结束状态落盘失败（运行锁仍会释放）: {}", e.getMessage());
        } finally {
            try {
                sectorHeatService.unfreeze();
            } catch (RuntimeException e) {
                LOG.warn("解除板块快照冻结失败: {}", e.getMessage());
            }
            try {
                factorEngine.setCacheOnly(false);
            } catch (RuntimeException e) {
                LOG.warn("复位因子缓存开关失败: {}", e.getMessage());
            }
            PrecomputeGlobals.step("factor").running = false;
        }
    }

    /** 当前进度快照（实现见 {@link PrecomputeJobProgress}）。 */
    public PrecomputeProgress getProgress() {
        return tracker.progress();
    }

    /** 预计算是否正在运行（供回测侧判断是否跳过实时补算）。 */
    public static boolean isRunning() { return PrecomputeJobProgress.isRunning(); }

    // ═══════════════════════════════════════════════════════════════
    // 全市场股票因子（虚拟线程并发）
    // ═══════════════════════════════════════════════════════════════

    /**
     * 全市场股票因子并发计算。
     *
     * <p>流程：
     * <ol>
     *   <li>获取全部 A 股代码列表（~5534 只）</li>
     *   <li>每只股票提交一个 VT，调用 {@link StockFactorCalculator#compute} 批量计算</li>
     *   <li>每 200 只股票算完打一次进度日志</li>
     *   <li>全部 VT 完成后，一次性写入 H2（减少事务开销）</li>
     * </ol>
     *
     * <p>内部实现 — 假定调用方已持有 running 锁（precomputeAll / precomputeIncremental 复用）。
     */
    private void precomputeAllStockFactorsInternal(LocalDate from, LocalDate to,
                                                   FactorWriteSessionPort.Session session) {
        tracker.phase("market-ctx");
        marketContext.precompute(from, to);
        tracker.phase("factors");
        factorEngine.setCacheOnly(true);  // 预计算只用本地缓存，不拉实时 API
        var allCodes = stockInfoIndex.allCnCodes();
        var tradingDays = PrecomputeCalendar.tradingDays(from, to);
        if (tradingDays.isEmpty()) {
            throw new IllegalArgumentException("预计算区间内没有交易日: " + from + " → " + to);
        }
        tracker.reset(allCodes.size());
        LOG.info("Precomputing factors for {} stocks across {} trading days [{}, {}]...",
            allCodes.size(), tradingDays.size(), from, to);

        var doneCounter = new AtomicInteger(0);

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

        // 边算边写：结果经有界队列交给单 writer 线程批量落盘。
        // 预加载全部完成后才启动 writer；任何异常路径都必须 abort，避免泄漏平台线程。
        var writer = new FactorRowWriter(store, marketStore, session);
        boolean finished = false;
        try {
        writer.start();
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
                    var result = calculator.compute(taskCode, tradingDays, fundCache.get(taskCode),
                        consensusCacheMap.get(taskCode), marginCacheMap.get(taskCode),
                        valuationCacheMap.get(taskCode));
                    try {
                        // writer 已失败时放弃本股结果，让主线程尽快收尾报错
                        if (!writer.submit(result)) return;
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    int done = doneCounter.incrementAndGet();
                    if (done % 100 == 0 || done == tracker.totalStocks()) {
                        tracker.progressed(done);
                        LOG.info("  progress: {}/{} ({}%)", done, tracker.totalStocks(), tracker.percent());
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
            tracker.completedAll();
            LOG.info("  progress: {}/{} (100%)", tracker.totalStocks(), tracker.totalStocks());
        }

        // 全部计算完成 → 通知 writer 收尾并等待落盘完成（失败会在这里抛出）
        writer.finish();
        finished = true;
        } finally {
            if (!finished) writer.abort();
        }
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

    /** 调度器使用：只做缺口检测，不执行写入。 */
    public record SyncPlan(boolean run, String mode, LocalDate from, LocalDate to, String message) {
        public static SyncPlan skip(String message) {
            return new SyncPlan(false, null, null, null, message);
        }
    }

    public boolean durableSubmissions() {
        return submissions.durable();
    }

    /** 只读检测 L1/L2 缺口与口径，供 durable sync 提交使用。 */
    public SyncPlan planSync() {
        String caliber;
        try {
            caliber = caliberStore == null
                ? FactorCaliber.CURRENT
                : caliberStore.caliber(StoragePaths.DB_FACTOR, FactorCaliber.KEY);
        } catch (RuntimeException e) {
            LOG.error("读取因子口径失败，本次 sync 跳过: {}", e.getMessage());
            return SyncPlan.skip("读取口径失败: " + e.getMessage());
        }
        if (FactorCaliber.isStale(caliber)) {
            if (isRunning()) return SyncPlan.skip("因子全量重算进行中，本次跳过");
            LocalDate l1Latest = latestL1Date();
            if (l1Latest == null) return SyncPlan.skip("L1 K 线数据为空，请先采集基础数据");
            return new SyncPlan(true, "all", LocalDate.of(1990, 1, 1), l1Latest,
                "口径过期（" + caliber + "），需要全量重算");
        }
        var l2Latest = store.latestAvailableDate();
        if (l2Latest.isEmpty()) return SyncPlan.skip(
            "L2 预计算数据为空，请先执行初始化（POST /api/precompute/factor）");
        LocalDate l1Latest = latestL1Date();
        if (l1Latest == null) return SyncPlan.skip("L1 K 线数据为空，请先采集基础数据");
        if (!l1Latest.isAfter(l2Latest.get())) {
            return SyncPlan.skip("已是最新 (L1=" + l1Latest + ", L2=" + l2Latest.get() + ")");
        }
        return new SyncPlan(true, "incremental", l2Latest.get().plusDays(1), l1Latest,
            "检测到 L1/L2 缺口");
    }

    // ═══════════════════════════════════════════════════════════════
    // 增量同步 — 数据管线内部联动（L1 采集 → L2 预计算）
    // ═══════════════════════════════════════════════════════════════

    /**
     * 增量同步：口径守卫 → 检测 L1→L2 缺口 → 触发增量预计算。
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
     * <h3>口径守卫（迁移后自愈）</h3>
     * factor.db 的 {@code caliber:factors} 不是当前口径时（例如成交额元→万元迁移后），
     * 旧因子整体作废：本方法**直接触发一次全量预计算**（清库 + 从 1990-01-01 重算 +
     * 成功后写回 CURRENT），而不是走增量（会把万元成交额接在元口径的历史上）或只报错。
     * 沿用全局 running 锁：已有预计算在跑时只报告"全量重算进行中"，不重复启动。
     *
     * <h3>初始化 vs 增量</h3>
     * L2 为空（且口径已是最新）时不自动触发全量预计算（那是另一条路径：
     * {@code POST /api/precompute/factor}）。本方法只负责"L2 已有数据，追上 L1 进度"的增量场景。
     *
     * <p>同步执行（不额外开线程），调用者应放在合适的上下文里（如 15:30 collect 任务末尾）。
     *
     * @return 同步结果，包含是否执行、起止日期、描述信息
     */
    public SyncResult sync() {
        var plan = planSync();
        if (!plan.run()) return new SyncResult(false, null, null, plan.message());
        try {
            if ("all".equals(plan.mode())) {
                LOG.warn("sync 触发全量重算 [{}, {}]（{}）", plan.from(), plan.to(), plan.message());
                precomputeAll(plan.from(), plan.to());
                return new SyncResult(true, plan.from(), plan.to(), "全量重算完成");
            }
            LOG.info("L1→L2 gap detected: [{}, {}], syncing...", plan.from(), plan.to());
            precomputeIncremental(plan.from(), plan.to());
            return new SyncResult(true, plan.from(), plan.to(), "同步完成");
        } catch (RuntimeException e) {
            if (e.getMessage() != null && e.getMessage().contains("正在运行中")) {
                return new SyncResult(false, null, null, "预计算正在运行中，本次跳过");
            }
            LOG.error("precompute sync failed: [{}, {}] — {}", plan.from(), plan.to(),
                e.getMessage(), e);
            return new SyncResult(false, plan.from(), plan.to(), "同步失败: " + e.getMessage());
        }
    }

    /**
     * 口径过期时的自愈：全量重算（清库 + 1990-01-01 起算）。
     *
     * <p>不重复启动：{@link #isRunning()} 与 {@code tracker.claim} 的 CAS 两道检查；
     * 已经在跑（无论全量还是增量）就只报告"进行中"，让调用方下一轮再看。
     */
    private SyncResult syncStaleCaliber(String caliber) {
        if (isRunning()) {
            LOG.info("因子口径过期（{}），但预计算正在运行中；本次 sync 跳过", caliber);
            return new SyncResult(false, null, null, "因子全量重算进行中，本次跳过");
        }
        LocalDate l1Latest = latestL1Date();
        if (l1Latest == null) {
            return new SyncResult(false, null, null,
                "L1 K 线数据为空，请先采集基础数据（口径 " + caliber + " 待全量重算）");
        }

        LocalDate from = LocalDate.of(1990, 1, 1);
        LocalDate to = l1Latest;
        LOG.warn("因子口径过期（{} ≠ {}）：sync 触发全量重算 [{}, {}]（会清库）",
            caliber, FactorCaliber.CURRENT, from, to);
        try {
            precomputeAll(from, to);
            LOG.info("口径过期全量重算完成: {} → {}", from, to);
            return new SyncResult(true, from, to, "口径过期（" + caliber + "），已全量重算");
        } catch (RuntimeException e) {
            // claim() 与上面的 isRunning() 之间被并发批次抢占 —— 不是失败，别误报
            if (e.getMessage() != null && e.getMessage().contains("正在运行中")) {
                LOG.info("全量重算已被其它任务启动: {}", e.getMessage());
                return new SyncResult(false, null, null, "因子全量重算进行中，本次跳过");
            }
            LOG.error("口径过期全量重算失败 — {}", e.getMessage(), e);
            return new SyncResult(false, from, to, "全量重算失败: " + e.getMessage());
        }
    }

    /** L1 边界 — 全量 A 股 K 线最新日期（只读文件尾部 4 字节，极快）。 */
    private LocalDate latestL1Date() {
        LocalDate l1Latest = null;
        for (String code : stockInfoIndex.allCnCodes()) {
            var d = klineStore.latestDate(code, Market.CN, KlinePeriod.DAILY);
            if (d.isPresent() && (l1Latest == null || d.get().isAfter(l1Latest))) {
                l1Latest = d.get();
            }
        }
        return l1Latest;
    }

    /**
     * 增量同步结果。
     * @param synced  是否实际执行了预计算
     * @param from    补算起始日期（synced=false 时为 null）
     * @param to      补算截止日期（synced=false 时为 null）
     * @param message 描述信息（已是最新 / 同步完成 / 口径过期已全量重算 / 全量重算进行中 / 错误原因） */
    public record SyncResult(boolean synced, LocalDate from, LocalDate to, String message) {}
}
