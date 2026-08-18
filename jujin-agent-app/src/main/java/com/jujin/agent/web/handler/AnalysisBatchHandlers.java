package com.jujin.agent.web.handler;

import com.jujin.agent.data.StoragePaths;
import com.jujin.agent.data.StockInfoIndex;
import com.jujin.agent.quant.BatchScoringService;
import com.jujin.agent.quant.BatchScoreEngine;
import com.jujin.agent.quant.Factor;
import com.jujin.agent.quant.FactorEngine;
import com.jujin.agent.quant.FactorPrecomputeService;
import com.jujin.agent.quant.PrecomputeGlobals;
import com.jujin.agent.quant.RecommendationService;
import com.jujin.agent.quant.StockFactors;
import com.jujin.agent.quant.StrategyDef;
import com.jujin.agent.quant.TechPrecomputeService;
import com.jujin.agent.quant.backtest.BacktestEngine;
import com.jujin.agent.quant.backtest.BacktestConfig;
import com.jujin.agent.quant.backtest.BacktestSerializer;
import com.jujin.agent.quant.backtest.PortfolioManagerImpl;
import com.jujin.agent.quant.backtest.MultiStrategySignalProvider;
import com.jujin.agent.quant.backtest.ScoringSignalProvider;
import com.jujin.agent.quant.backtest.ScoringSignalProviderFactory;
import com.jujin.agent.quant.backtest.KlineMarketDataAccessFactory;
import com.jujin.agent.quant.backtest.StrategyParams;
import com.jujin.agent.quant.strategy.StrategyPlugin;
import com.jujin.agent.quant.backtest.trade.MultiStrategyConfig;
import com.jujin.agent.quant.backtest.trade.TradingStrategy;
import com.jujin.agent.data.SectorRSService;
import com.jujin.agent.data.db.PrecomputedFactorStore;
import com.jujin.freeway.commons.logging.JULFileHandler;
import com.jujin.freeway.http.HttpContext;
import com.jujin.freeway.http.route.RouteHandler;
import com.jujin.freeway.ioc.annotation.Inject;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static com.jujin.agent.web.ApiSupport.intParam;
import static com.jujin.agent.web.ApiSupport.pathVar;
import static com.jujin.agent.web.ApiSupport.queryParam;

/**
 * Batch diagnosis route handlers — scoring, status, and query.
 */
public final class AnalysisBatchHandlers {

    private static final Logger LOG = LoggerFactory.getLogger(AnalysisBatchHandlers.class);

    private AnalysisBatchHandlers() {}

    private static void error(HttpContext ctx, Exception e) {
        LOG.error("Batch handler error", e);
        try { ctx.sendJson(500, Map.of("error", "internal error")); } catch (java.io.IOException ignored) {}
    }

    /** POST /api/batch/run — 触发一次全量评分。 */
    public static final class BatchRun implements RouteHandler {
        private final BatchScoringService service;
        private final com.jujin.freeway.ioc.EventBus eventBus;
        public BatchRun(@Inject BatchScoringService service,
                        @Inject com.jujin.freeway.ioc.EventBus eventBus) {
            this.service = service;
            this.eventBus = eventBus;
        }
        @Override public void handle(HttpContext ctx) throws Exception {
            try {
                if (service.isRunning()) {
                    ctx.sendJson(409, Map.of("error", "already running"));
                    return;
                }
                var result = service.run();
                // 批量评分完成事件 → SSE/WebHook（替代消费方轮询/静态标志）
                eventBus.publish(new com.jujin.agent.analysis.event.AnalysisEvents.BatchScoresReady(
                    result.date(), result.totalScored(), result.topCount()));
                ctx.sendJson(200, result.toJson());
            } catch (Exception e) { error(ctx, e); }
        }
    }

    /** GET /api/batch/status — 查看运行状态。 */
    public static final class BatchStatus implements RouteHandler {
        private final BatchScoringService service;
        public BatchStatus(@Inject BatchScoringService service) { this.service = service; }
        @Override public void handle(HttpContext ctx) throws Exception {
            try {
                var status = service.getLastStatus();
                var m = status.toJson();
                m.put("running", service.isRunning());
                ctx.sendJson(200, m);
            } catch (Exception e) { error(ctx, e); }
        }
    }

    /** GET /api/batch/scores — 查询评分结果。 */
    public static final class BatchScores implements RouteHandler {
        private final BatchScoringService service;
        public BatchScores(@Inject BatchScoringService service) { this.service = service; }
        @Override public void handle(HttpContext ctx) throws Exception {
            try {
                String dateStr = queryParam(ctx, "date", LocalDate.now().toString());
                int topN = intParam(ctx, "topN", 50);
                String strategy = queryParam(ctx, "strategy");
                var date = LocalDate.parse(dateStr);
                var scores = service.queryScores(date, topN, strategy);
                var result = new LinkedHashMap<String, Object>();
                result.put("date", dateStr);
                result.put("count", scores.size());
                result.put("strategy", strategy != null ? strategy : "all");
                result.put("scores", scores.stream().map(s -> (Map<String, Object>) s.toJson()).toList());
                ctx.sendJson(200, result);
            } catch (Exception e) { error(ctx, e); }
        }
    }

    /** DELETE /api/batch — 取消运行中的评分。 */
    public static final class BatchStop implements RouteHandler {
        private final BatchScoringService service;
        public BatchStop(@Inject BatchScoringService service) { this.service = service; }
        @Override public void handle(HttpContext ctx) throws Exception {
            service.cancel();
            ctx.sendJson(200, Map.of("status", "cancelling"));
        }
    }

    /** GET /api/batch/recommendations — 查看荐股。 */
    public static final class BatchRecommendations implements RouteHandler {
        private final RecommendationService service;
        public BatchRecommendations(@Inject RecommendationService service) { this.service = service; }
        @Override public void handle(HttpContext ctx) throws Exception {
            try {
                var rec = service.getLatest();
                if (rec == null) {
                    ctx.sendJson(404, Map.of("error", "no recommendations available",
                        "hint", "run POST /api/batch/run first"));
                    return;
                }
                ctx.sendJson(200, rec.toJson());
            } catch (Exception e) { error(ctx, e); }
        }
    }

    /** GET /api/precompute/readiness — 检查预计算数据就绪状态。 */
    public static final class PrecomputeReadiness implements RouteHandler {
        private final FactorPrecomputeService service;
        public PrecomputeReadiness(@Inject FactorPrecomputeService service) { this.service = service; }
        @Override public void handle(HttpContext ctx) throws Exception {
            try {
                var today = LocalDate.now();
                String fromStr = queryParam(ctx, "from", today.minusYears(1).toString());
                String toStr = queryParam(ctx, "to", today.toString());
                var report = service.checkReadiness(LocalDate.parse(fromStr), LocalDate.parse(toStr));
                var m = new LinkedHashMap<String, Object>();
                m.put("ready", report.ready());
                m.put("issues", report.issues());
                m.put("readyFactors", report.readyFactors());
                m.put("skippedFactors", report.skippedFactors());
                ctx.sendJson(200, m);
            } catch (Exception e) { error(ctx, e); }
        }
    }

    /** GET /api/precompute/status — 查看预计算状态（覆盖范围 + 运行进度）。 */
    public static final class PrecomputeStatus implements RouteHandler {
        private final FactorPrecomputeService factorService;
        public PrecomputeStatus(@Inject FactorPrecomputeService factorService) {
            this.factorService = factorService;
        }
        @Override public void handle(HttpContext ctx) throws Exception {
            try {
                var s = factorService.getStatus();
                var p = factorService.getProgress();
                var m = new LinkedHashMap<String, Object>();
                m.put("earliestDate", s.earliestDate() != null ? s.earliestDate().toString() : "无");
                m.put("latestDate", s.latestDate() != null ? s.latestDate().toString() : "无");
                m.put("tradingDays", s.tradingDays());
                m.put("totalFactorRows", s.totalFactorRows());
                m.put("running", p.running());
                m.put("phase", p.phase());
                m.put("totalStocks", p.totalStocks());
                m.put("doneStocks", p.doneStocks());
                m.put("progressPct", p.pct());
                ctx.sendJson(200, m);
            } catch (Exception e) { error(ctx, e); }
        }
    }

    /** POST /api/precompute/reset — 清空所有预计算数据。 */
    public static final class PrecomputeReset implements RouteHandler {
        private final PrecomputedFactorStore store;
        public PrecomputeReset(@Inject PrecomputedFactorStore store) { this.store = store; }
        @Override public void handle(HttpContext ctx) throws Exception {
            try {
                store.truncateAll();
                ctx.sendJson(200, Map.of("status", "truncated"));
            } catch (Exception e) { error(ctx, e); }
        }
    }

    /** POST /api/precompute/factor — 只算策略因子。 */
    public static final class PrecomputeFactor implements RouteHandler {
        private final FactorPrecomputeService precomputeService;
        private final com.jujin.freeway.ioc.EventBus eventBus;
        public PrecomputeFactor(@Inject FactorPrecomputeService precomputeService,
                                @Inject com.jujin.freeway.ioc.EventBus eventBus) {
            this.precomputeService = precomputeService;
            this.eventBus = eventBus;
        }
        @Override public void handle(HttpContext ctx) throws Exception {
            try {
                String fromStr = queryParam(ctx, "from", LocalDate.now().minusYears(3).toString());
                String toStr = queryParam(ctx, "to", LocalDate.now().toString());
                var from = LocalDate.parse(fromStr); var to = LocalDate.parse(toStr);
                var p = precomputeService.getProgress();
                if (p.running()) { ctx.sendJson(409, Map.of("error", "预计算正在运行中")); return; }
                ctx.sendJson(202, Map.of("status","started","from",from.toString(),"to",to.toString()));
                Thread.ofVirtual().name("precompute-factor").start(() -> {
                    try {
                        precomputeService.precomputeAllStockFactors(from, to);
                        eventBus.publish(new com.jujin.agent.analysis.event.AnalysisEvents.PrecomputeCompleted(
                            from, to, "factor"));
                    } catch (Exception e) {
                        LOG.error("Factor precompute failed", e);
                        eventBus.publish(new com.jujin.agent.analysis.event.AnalysisEvents.PrecomputeFailed(
                            from, to, "factor", e.getMessage()));
                    }
                });
            } catch (Exception e) { error(ctx, e); }
        }
    }

    /** POST /api/precompute/tech — 只算技术指标。 */
    public static final class PrecomputeTech implements RouteHandler {
        private final TechPrecomputeService techPrecomputeService;
        private final com.jujin.freeway.ioc.EventBus eventBus;
        public PrecomputeTech(@Inject TechPrecomputeService techPrecomputeService,
                              @Inject com.jujin.freeway.ioc.EventBus eventBus) {
            this.techPrecomputeService = techPrecomputeService;
            this.eventBus = eventBus;
        }
        @Override public void handle(HttpContext ctx) throws Exception {
            try {
                String fromStr = queryParam(ctx, "from", LocalDate.now().minusYears(3).toString());
                String toStr = queryParam(ctx, "to", LocalDate.now().toString());
                var from = LocalDate.parse(fromStr); var to = LocalDate.parse(toStr);
                ctx.sendJson(202, Map.of("status","started","from",from.toString(),"to",to.toString()));
                Thread.ofVirtual().name("precompute-tech").start(() -> {
                    try {
                        techPrecomputeService.precomputeAll(from, to);
                        eventBus.publish(new com.jujin.agent.analysis.event.AnalysisEvents.PrecomputeCompleted(
                            from, to, "tech"));
                    } catch (Exception e) {
                        LOG.error("Tech precompute failed", e);
                        eventBus.publish(new com.jujin.agent.analysis.event.AnalysisEvents.PrecomputeFailed(
                            from, to, "tech", e.getMessage()));
                    }
                });
            } catch (Exception e) { error(ctx, e); }
        }
    }

    /** POST /api/precompute/reset/tech — 清空 tech_indicators 表。 */
    public static final class PrecomputeResetTech implements RouteHandler {
        private final PrecomputedFactorStore store;
        public PrecomputeResetTech(@Inject PrecomputedFactorStore store) { this.store = store; }
        @Override public void handle(HttpContext ctx) throws Exception {
            try {
                store.truncateTech();
                ctx.sendJson(200, Map.of("status", "tech_truncated"));
            } catch (Exception e) { error(ctx, e); }
        }
    }

    /** GET /api/precompute/tech-status — 技术指标独立进度。 */
    public static final class PrecomputeTechStatus implements RouteHandler {
        @Inject public PrecomputeTechStatus() {}
        @Override public void handle(HttpContext ctx) throws Exception {
            try {
                var m = new LinkedHashMap<String, Object>();
                var tech = PrecomputeGlobals.step("tech");
                m.put("running", tech.running);
                m.put("progressPct", tech.total > 0 ? tech.done * 100 / tech.total : 0);
                m.put("totalStocks", tech.total);
                m.put("doneStocks", tech.done);
                ctx.sendJson(200, m);
            } catch (Exception e) { error(ctx, e); }
        }
    }

    /**
     * POST /api/backtest/run — 运行策略回测。
     *
     * <p>流程：初始化参数 → initProgress 获取 8 字符 runId → 202 → VT 执行。
     * VT 内部流程：
     * <ol>
     *   <li>new KlineMarketDataAccess（独立实例，互不干扰）</li>
     *   <li>preloadRange 预加载市场上下文到内存</li>
     *   <li>engine.run() 逐日推进，每日回调 updateProgress</li>
     *   <li>serializer.persist(result, runId) 写入 outputs/backtest/
     *       （文件名格式 {@code {strategyId}_{start}_{end}_{timestamp}.{runId}.json}，
     *       通过 {@code GET /api/backtest/results/{runId}} 精确查找）</li>
     *   <li>成功: finishProgress(runId) 清理进度；失败: failProgress(runId, error) 保留错误信息</li>
     * </ol>
     *
     * <p>每个回测独立实例 + 独立进度跟踪，支持多 VT 并发。
     */
    public static final class BacktestRun implements RouteHandler {
        /** 回测并发上限 — 每次回测预加载全市场数据 + 独立日志文件（可达 100MB），
         *  无上限并发会内存/磁盘双耗尽（历史缺陷）。 */
        private static final int MAX_CONCURRENT_BACKTESTS = 3;
        private static final java.util.concurrent.Semaphore BACKTEST_SLOTS =
            new java.util.concurrent.Semaphore(MAX_CONCURRENT_BACKTESTS, true);

        private final BacktestEngine engine;
        private final BacktestSerializer serializer;
        private final SectorRSService sectorRSService;
        private final com.jujin.agent.quant.SectorHeatService sectorHeatService;
        private final BatchScoringService batchService;
        private final ScoringSignalProviderFactory scoringSignalProviderFactory;
        private final KlineMarketDataAccessFactory klineMarketDataAccessFactory;
        private final com.jujin.freeway.ioc.EventBus eventBus;
        private final List<StrategyPlugin> strategyPlugins;
        private final com.jujin.agent.analysis.StrategyHealthService strategyHealth;
        private final java.nio.file.Path appDir;

        public BacktestRun(@Inject BacktestEngine engine,
                           @Inject BacktestSerializer serializer,
                           @Inject SectorRSService sectorRSService,
                           @Inject com.jujin.agent.quant.SectorHeatService sectorHeatService,
                           @Inject BatchScoringService batchService,
                           @Inject ScoringSignalProviderFactory scoringSignalProviderFactory,
                           @Inject KlineMarketDataAccessFactory klineMarketDataAccessFactory,
                           @Inject com.jujin.freeway.ioc.EventBus eventBus,
                           @Inject List<StrategyPlugin> strategyPlugins,
                           @Inject com.jujin.agent.analysis.StrategyHealthService strategyHealth,
                           @Inject("appDir") java.nio.file.Path appDir) {
            this.engine = engine;
            this.serializer = serializer;
            this.sectorRSService = sectorRSService;
            this.sectorHeatService = sectorHeatService;
            this.batchService = batchService;
            this.scoringSignalProviderFactory = scoringSignalProviderFactory;
            this.klineMarketDataAccessFactory = klineMarketDataAccessFactory;
            this.eventBus = eventBus;
            this.strategyPlugins = strategyPlugins;
            this.strategyHealth = strategyHealth;
            this.appDir = appDir;
        }

        /** 按业务 id 解析策略插件（含 CLI/API 兼容别名）。null 表示未知策略。 */
        private StrategyPlugin resolvePlugin(String strategyId) {
            String canonical = StrategyPlugin.canonicalId(strategyId);
            return strategyPlugins.stream()
                .filter(p -> p.id().equals(canonical))
                .findFirst().orElse(null);
        }

        private String availableStrategies() {
            return strategyPlugins.stream()
                .map(StrategyPlugin::id)
                .collect(java.util.stream.Collectors.joining(", ")) + ", multi";
        }

        @Override public void handle(HttpContext ctx) throws Exception {
            if (batchService.isRunning()) {
                ctx.sendJson(409, Map.of("error", "批量评分正在运行，请稍后再试"));
                return;
            }
            // 任务启动标志：异步任务接手信号量后由任务 finally 释放；
            // 启动前抛异常（未知策略/initProgress 失败等）则由 catch 释放，防泄漏。
            var backtestTaskStarted = new java.util.concurrent.atomic.AtomicBoolean(false);
            try {
                String strategyId = queryParam(ctx, "strategy", "momentum");
                String style = queryParam(ctx, "style", "balanced");
                int topN = intParam(ctx, "topN", 30);
                String startStr = queryParam(ctx, "start");
                if (startStr == null || startStr.isBlank()) {
                    ctx.sendJson(400, Map.of("error", "start parameter required (YYYY-MM-DD)"));
                    return;
                }
                String endStr = queryParam(ctx, "end", LocalDate.now().toString());
                double capital;
                try {
                    capital = Double.parseDouble(queryParam(ctx, "capital", "1000000"));
                } catch (NumberFormatException e) {
                    ctx.sendJson(400, Map.of("error", "capital must be a number"));
                    return;
                }
                if (!Double.isFinite(capital) || capital <= 0) {
                    ctx.sendJson(400, Map.of("error", "capital must be a positive finite number"));
                    return;
                }
                LocalDate start, end;
                try {
                    start = LocalDate.parse(startStr);
                    end = LocalDate.parse(endStr);
                } catch (java.time.format.DateTimeParseException e) {
                    ctx.sendJson(400, Map.of("error", "start/end must be YYYY-MM-DD"));
                    return;
                }
                if (!end.isAfter(start)) {
                    ctx.sendJson(400, Map.of("error", "end must be after start"));
                    return;
                }
                if (!BACKTEST_SLOTS.tryAcquire()) {
                    ctx.sendJson(429, Map.of("error",
                        "回测并发已达上限（" + MAX_CONCURRENT_BACKTESTS + " 个），请稍后再试"));
                    return;
                }
                // ── 多策略模式 ──
                if ("multi".equalsIgnoreCase(strategyId)) {
                    var multiCfg = switch (style.toLowerCase()) {
                        case "conservative" -> MultiStrategyConfig.conservative();
                        case "aggressive"  -> MultiStrategyConfig.aggressive();
                        default            -> MultiStrategyConfig.balanced();
                    };

                    // 全部已注册插件构建策略实例；实际参与以 MultiStrategyConfig 配比为准
                    // （allocations 含该插件 id 才分配资金，移除插件 = 自动退出组合）
                    var strategies = new LinkedHashMap<String, TradingStrategy>();
                    var provMap = new LinkedHashMap<String, ScoringSignalProvider>();
                    for (var plugin : strategyPlugins) {
                        if (strategyHealth.isDisabled(plugin.id())) {
                            LOG.warn("[backtest] 多策略跳过自检失败插件 {}", plugin.id());
                            continue;
                        }
                        strategies.put(plugin.id(), plugin.createStrategy());
                        provMap.put(plugin.id(),
                            scoringSignalProviderFactory.create(plugin).withAppDir(appDir));
                    }

                    var multiProvider = new MultiStrategySignalProvider(multiCfg, strategies, provMap);
                    var multiBench = "000905";  // 中证500 作为多策略基准
                    var multiConfig = new BacktestConfig(start, end, capital,
                        BacktestConfig.DEFAULT_STAMP_TAX, BacktestConfig.DEFAULT_COMMISSION,
                        BacktestConfig.DEFAULT_SLIPPAGE, multiBench,
                        BacktestConfig.DEFAULT_MIN_COMMISSION,
            BacktestConfig.DEFAULT_TRANSFER_FEE);
                    var portfolio = new PortfolioManagerImpl(capital, 0.20, 0.05, false);

                    int totalDays = (int) java.time.temporal.ChronoUnit.DAYS.between(start, end);
                    String runId = BacktestEngine.initProgress("multi-" + style, totalDays);
                    ctx.sendJson(202, Map.of("status", "started", "strategy", "multi", "style", style,
                        "runId", runId, "totalDays", totalDays));

                    Thread.ofVirtual().name("backtest-" + runId).start(() -> {
                        var bridge = new com.jujin.agent.analysis.event.BacktestEventBridge(runId, eventBus);
                        try {
                            var marketData = klineMarketDataAccessFactory.create();
                            marketData.preloadRange(start, end);
                            var dayCounter = new java.util.concurrent.atomic.AtomicInteger(0);
                            var result = engine.run(multiConfig, multiProvider, marketData, portfolio,
                                d -> {
                                    int day = dayCounter.incrementAndGet();
                                    BacktestEngine.updateProgress(runId, day, d.toString());
                                    bridge.progress(d, day);
                                },
                                bridge);
                            serializer.persist(result, runId);
                            bridge.publishCompleted();  // persist 完成后才发布终态（CLI 取结果不 404）
                            BacktestEngine.finishProgress(runId);
                        } catch (Exception e) {
                            LOG.error("Backtest failed runId={}", runId, e);
                            BacktestEngine.failProgress(runId, e.getMessage());
                            bridge.failed(e.getMessage());
                        } finally {
                            BACKTEST_SLOTS.release();
                        }
                    });
                    backtestTaskStarted.set(true);
                    return;
                }
                var plugin = resolvePlugin(strategyId);
                if (plugin == null) {
                    throw new IllegalArgumentException(
                        "未知策略: " + strategyId + " (可选: " + availableStrategies() + ")");
                }
                // 自检处置: 静态错误 → 禁用 → 回退 VALUE（保证回测请求不中断）
                if (strategyHealth.isDisabled(plugin.id())) {
                    LOG.warn("[backtest] 策略 {} 自检未通过被禁用, 回退 value", plugin.id());
                    plugin = resolvePlugin("value");
                    if (plugin == null || strategyHealth.isDisabled(plugin.id())) {
                        throw new IllegalArgumentException("回退策略 value 不可用");
                    }
                }
                var config = new BacktestConfig(
                    start, end, capital,
                    BacktestConfig.DEFAULT_STAMP_TAX,
                    BacktestConfig.DEFAULT_COMMISSION,
                    BacktestConfig.DEFAULT_SLIPPAGE,
                    plugin.benchmarkCode(),
                    BacktestConfig.DEFAULT_MIN_COMMISSION,
            BacktestConfig.DEFAULT_TRANSFER_FEE);

                var provider = scoringSignalProviderFactory.create(plugin).withAppDir(appDir);
                boolean contrarian = "value".equals(strategyId);
                var portfolio = new PortfolioManagerImpl(config.initialCapital(),
                    StrategyParams.defaultsFor(strategyId).trade().singleMaxPct() / 100.0,
                    StrategyParams.defaultsFor(strategyId).trade().cashBufferPct() / 100.0,
                    contrarian);

                // 每个回测独立实例 + 独立进度跟踪，支持并发
                int totalDays = (int) java.time.temporal.ChronoUnit.DAYS.between(start, end);
                String runId = BacktestEngine.initProgress(strategyId, totalDays);

                ctx.sendJson(202, Map.of(
                    "status", "started",
                    "strategy", strategyId,
                    "runId", runId,
                    "totalDays", totalDays));

                Thread.ofVirtual().name("backtest-" + runId).start(() -> {
                    var btLogger = java.util.logging.Logger.getLogger("com.jujin.agent.quant.backtest");
                    JULFileHandler btHandler = null;
                    var bridge = new com.jujin.agent.analysis.event.BacktestEventBridge(runId, eventBus);
                    try {
                        // 为本次回测创建独立日志文件
                        var ts = java.time.LocalDateTime.now()
                            .format(java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"));
                        var logPath = StoragePaths.ROOT.resolve("logs")
                            .resolve("backtest-" + strategyId + "-" + ts + ".log");
                        java.nio.file.Files.createDirectories(logPath.getParent());
                        btHandler = new JULFileHandler(logPath.toString(),
                            104857600L, 30, true);
                        btHandler.setLevel(java.util.logging.Level.ALL);
                        btLogger.addHandler(btHandler);

                        var md = klineMarketDataAccessFactory.create();
                        md.preloadRange(start, end);
                        var dayCounter = new java.util.concurrent.atomic.AtomicInteger(0);
                        var result = engine.run(config, provider, md, portfolio,
                            d -> {
                                int day = dayCounter.incrementAndGet();
                                BacktestEngine.updateProgress(runId, day, d.toString());
                                bridge.progress(d, day);
                            },
                            bridge);
                        serializer.persist(result, runId);
                        bridge.publishCompleted();  // persist 完成后才发布终态（CLI 取结果不 404）
                        BacktestEngine.finishProgress(runId);
                        LOG.info("Backtest done: runId={}, return={}",
                            runId, result.metrics().totalReturn());
                    } catch (Exception e) {
                        LOG.error("Backtest failed runId={}", runId, e);
                        BacktestEngine.failProgress(runId, e.getMessage());
                        bridge.failed(e.getMessage());
                    } finally {
                        if (btHandler != null) {
                            btLogger.removeHandler(btHandler);
                            btHandler.close();
                        }
                        BACKTEST_SLOTS.release();
                    }
                });
                backtestTaskStarted.set(true);
            } catch (Exception e) {
                if (!backtestTaskStarted.get()) BACKTEST_SLOTS.release();
                error(ctx, e);
            }
        }

    }

    /**
     * GET /api/backtest/progress?runId=xxx — 查看回测进度。
     *
     * <p>按 runId 查询 {@code BacktestEngine} 中的进度快照，
     * 返回 {running, strategyId, currentDay, totalDays, date}。
     * CLI {@code fa backtest --strategy} 在提交后轮询此接口，
     * 每秒请求一次，实时显示当前到达的日期。
     *
     * <p>进度信息由 VT 内的每日回调 {@link BacktestEngine#updateProgress} 更新。
     */
    public static final class BacktestProgress implements RouteHandler {
        public BacktestProgress() {}
        @Override public void handle(HttpContext ctx) throws Exception {
            String runId = queryParam(ctx, "runId", "");
            var p = com.jujin.agent.quant.backtest.BacktestEngine.getProgress(runId);
            var m = new LinkedHashMap<String, Object>();
            m.put("running", p.running());
            m.put("strategyId", p.strategyId());
            m.put("currentDay", p.currentDay());
            m.put("totalDays", p.totalDays());
            m.put("date", p.date());
            ctx.sendJson(200, m);
        }
    }

    /**
     * GET /api/backtest/results — 查看最近回测结果列表。
     *
     * <p>读 {@code outputs/backtest/log.jsonl}（JSONL 格式，每行一条摘要，含 runId），
     * 取最后 N 条并倒序返回（最新在前）。
     *
     * <p>用 RandomAccessFile 反向 seek，只读文件末尾部分，避免全量加载。
     */
    public static final class BacktestResultsList implements RouteHandler {
        public BacktestResultsList() {}
        @Override public void handle(HttpContext ctx) throws Exception {
            try {
                int limit = com.jujin.agent.web.ApiSupport.intParam(ctx, "limit", 20);
                var logFile = StoragePaths.ROOT.resolve(StoragePaths.OUTPUTS_BACKTEST).resolve("log.jsonl");
                if (!java.nio.file.Files.exists(logFile)) {
                    ctx.sendJson(200, Map.of("results", List.of()));
                    return;
                }
                // 反向 seek 只读末尾部分，每条日志约 200 字节，64KB 可覆盖约 300 条
                var results = readTailLines(logFile, limit);
                ctx.sendJson(200, Map.of("results", results));
            } catch (Exception e) { error(ctx, e); }
        }

        /** 读取 JSONL 文件末尾 N 行，解析为 JSON 对象列表（最新在前）。 */
        private static List<Object> readTailLines(java.nio.file.Path file, int limit) throws Exception {
            long fileLen = java.nio.file.Files.size(file);
            if (fileLen == 0) return List.of();
            // 读末尾 64KB（足够覆盖绝大多数场景），文件较小时读全部
            int bufSize = (int) Math.min(fileLen, 65536);
            try (var raf = new java.io.RandomAccessFile(file.toFile(), "r")) {
                raf.seek(fileLen - bufSize);
                byte[] buf = new byte[bufSize];
                raf.readFully(buf);
                // 从 buf 中提取行。如果是从中间截断，丢弃第一行（可能不完整）
                String tail = new String(buf, java.nio.charset.StandardCharsets.UTF_8);
                String[] allLines = tail.split("\n", -1);
                int startIdx = (bufSize < fileLen) ? 1 : 0; // 截断位置的第一行可能不完整
                var lines = new java.util.ArrayList<String>();
                for (int i = startIdx; i < allLines.length; i++) {
                    String line = allLines[i].strip();
                    if (!line.isEmpty()) lines.add(line);
                }
                // 取最后 N 条
                var result = new java.util.ArrayList<Object>();
                for (int i = Math.max(0, lines.size() - limit); i < lines.size(); i++) {
                    try {
                        result.add(com.jujin.freeway.commons.json.JsonUtils.parse(lines.get(i)));
                    } catch (Exception ignored) {}
                }
                // 倒序（最新在前）
                java.util.Collections.reverse(result);
                return result;
            }
        }
    }

    /**
     * GET /api/backtest/results/{runId} — 按 runId 查看完整回测结果。
     *
     * <p>在 {@code outputs/backtest/} 目录中按 {@code .{runId}.json} 后缀精确匹配
     * 版本快照文件（格式 {@code {strategyId}_{start}_{end}_{timestamp}.{runId}.json}，
     * 由 {@link BacktestSerializer#persist} 生成）。
     * 未命中时回退到 {@code latest_result.json}。
     */
    public static final class BacktestResultGet implements RouteHandler {
        public BacktestResultGet() {}
        @Override public void handle(HttpContext ctx) throws Exception {
            try {
                String runId = com.jujin.agent.web.ApiSupport.pathVar(ctx, "runId");
                var dir = StoragePaths.ROOT.resolve(StoragePaths.OUTPUTS_BACKTEST);
                if (!java.nio.file.Files.exists(dir)) {
                    ctx.sendJson(404, Map.of("error", "not found"));
                    return;
                }
                // 精确匹配: 文件名以 "runId.json" 结尾（含前缀 ".runId.json" 防止 abc 匹配 abcde）
                var suffix = "." + runId + ".json";
                try (var files = java.nio.file.Files.list(dir)) {
                    var match = files
                        .filter(f -> f.getFileName().toString().endsWith(suffix))
                        .findFirst();
                    if (match.isPresent()) {
                        var json = java.nio.file.Files.readString(match.get());
                        ctx.sendJson(200, com.jujin.freeway.commons.json.JsonUtils.parse(json));
                    } else {
                        ctx.sendJson(404, Map.of("error", "not found"));
                    }
                }
            } catch (Exception e) { error(ctx, e); }
        }
    }

    /** GET /api/strategy/score/{code} — 单只股票多策略评分 + 因子明细。 */
    public static final class StrategyScore implements RouteHandler {
        private final BatchScoreEngine scoreEngine;
        private final StockInfoIndex stockInfoIndex;
        private final FactorEngine factorEngine;
        private final List<StrategyPlugin> strategyPlugins;

        @Inject
        public StrategyScore(BatchScoreEngine scoreEngine, StockInfoIndex stockInfoIndex,
                              FactorEngine factorEngine, List<StrategyPlugin> strategyPlugins) {
            this.scoreEngine = scoreEngine;
            this.stockInfoIndex = stockInfoIndex;
            this.factorEngine = factorEngine;
            this.strategyPlugins = strategyPlugins;
        }

        @Override public void handle(HttpContext ctx) throws Exception {
            try {
                String code = pathVar(ctx, "code");
                String strategy = queryParam(ctx, "strategy", "");
                var identity = stockInfoIndex.getIdentity(code);
                if (identity == null) {
                    ctx.sendJson(404, Map.of("error", "未知股票: " + code));
                    return;
                }

                var score = scoreEngine.scoreStock(identity);
                if (score == null) {
                    ctx.sendJson(404, Map.of("error", "数据不足，无法评分: " + code));
                    return;
                }

                // 获取因子明细
                var factors = factorEngine.compute(identity, java.time.LocalDate.now());
                var result = new LinkedHashMap<String, Object>();
                result.put("code", score.code());
                result.put("name", score.name());
                result.put("industry", score.industry());

                // 四策略综合分
                var scores = new LinkedHashMap<String, Object>();
                scores.put("aigu", Math.round(score.aiguScore() * 10) / 10.0);
                scores.put("value", Math.round(score.valueScore() * 10) / 10.0);
                scores.put("momentum", Math.round(score.momentumScore() * 10) / 10.0);
                scores.put("garp", Math.round(score.garpScore() * 10) / 10.0);
                result.put("scores", scores);

                // 因子明细 — 按 strategy 过滤或全量；未知策略回退 value（与旧 StrategyDef.fromId 兜底一致）
                if (!strategy.isBlank()) {
                    var plugin = resolvePlugin(strategy);
                    if (plugin == null) plugin = resolvePlugin("value");
                    if (plugin != null) {
                        result.put("strategy", plugin.id());
                        result.put("strategyLabel", plugin.label());
                        result.put("factors", factorsForStrategy(factors, plugin));
                    } else {
                        result.put("strategy", StrategyPlugin.canonicalId(strategy));
                        result.put("factors", factorsSummary(factors));
                    }
                } else {
                    // 默认：返回所有 AIGU + 技术 + 动量核心因子
                    result.put("factors", factorsSummary(factors));
                }
                result.put("roadmapStage", Math.round(score.roadmapStage()));

                ctx.sendJson(200, result);
            } catch (Exception e) { error(ctx, e); }
        }

        /** 按业务 id 解析策略插件（含 CLI/API 兼容别名）。null 表示未知策略。 */
        private StrategyPlugin resolvePlugin(String strategyId) {
            String canonical = StrategyPlugin.canonicalId(strategyId);
            return strategyPlugins.stream()
                .filter(p -> p.id().equals(canonical))
                .findFirst().orElse(null);
        }

        /** 返回指定策略有权重的全部因子（包含权重和强度）。 */
        private static Map<String, Object> factorsForStrategy(StockFactors factors, StrategyPlugin plugin) {
            var weights = plugin.factorWeights();
            var list = new java.util.ArrayList<Map<String, Object>>();
            // 按权重绝对值降序排列
            weights.entrySet().stream()
                .filter(e -> e.getValue() != 0)
                .sorted((a, b) -> Double.compare(Math.abs(b.getValue()), Math.abs(a.getValue())))
                .forEach(e -> {
                    var m = new LinkedHashMap<String, Object>();
                    Factor f = e.getKey();
                    double w = Math.round(e.getValue() * 1000) / 1000.0;
                    m.put("factor", f.name());
                    m.put("category", f.category().name());
                    m.put("weight", w);
                    m.put("intensity", factors.has(f) ? Math.round(factors.get(f) * 10) / 10.0 : null);
                    m.put("direction", w > 0 ? "正向" : w < 0 ? "负向" : "中性");
                    list.add(m);
                });
            return Map.of("count", list.size(), "items", list);
        }

        /** 返回核心里程碑因子摘要（AIGU + 技术 + 动量 + 资金）。 */
        private static Map<String, Object> factorsSummary(StockFactors factors) {
            var groups = new LinkedHashMap<String, Object>();
            for (var g : List.of(
                Map.entry("AIGU", List.of(Factor.ROADMAP, Factor.ACCUMULATION, Factor.REVERSAL,
                    Factor.PATTERN_123, Factor.COUNTER_STRIKE, Factor.VOL_PRICE_DIR)),
                Map.entry("技术", List.of(Factor.MACD_DIF, Factor.RSI, Factor.BOLL_PCT_B)),
                Map.entry("动量", List.of(Factor.MOMENTUM, Factor.PRICE52W, Factor.VOLUME)),
                Map.entry("质量底线", List.of(Factor.TRUE_PROFIT, Factor.STABILITY, Factor.DEBT))
            )) {
                var items = new LinkedHashMap<String, Double>();
                g.getValue().forEach(f -> {
                    if (factors.has(f)) items.put(f.name(), Math.round(factors.get(f) * 10) / 10.0);
                });
                if (!items.isEmpty()) groups.put(g.getKey(), items);
            }
            return groups;
        }
    }

    /** GET /api/backtest/latest — 读取最近回测结果（按策略分文件，取 mtime 最新）。 */
    public static final class BacktestLatest implements RouteHandler {
        public BacktestLatest() {}
        @Override public void handle(HttpContext ctx) throws Exception {
            try {
                var dir = java.nio.file.Path.of(
                    System.getProperty("user.home"), ".jujin-agent", "outputs", "backtest");
                var legacy = dir.resolve("latest_result.json");
                // 写入方按策略分文件（latest_{strategyId}_result.json）— 兼容旧文件并取最新
                java.nio.file.Path f = java.nio.file.Files.exists(legacy) ? legacy : null;
                if (f == null && java.nio.file.Files.isDirectory(dir)) {
                    try (var files = java.nio.file.Files.list(dir)) {
                        f = files
                            .filter(p -> p.getFileName().toString().startsWith("latest_")
                                && p.getFileName().toString().endsWith("_result.json"))
                            .max(java.util.Comparator.comparingLong(p -> {
                                try { return java.nio.file.Files.getLastModifiedTime(p).toMillis(); }
                                catch (Exception e) { return 0; }
                            }))
                            .orElse(null);
                    }
                }
                if (f == null || !java.nio.file.Files.exists(f)) {
                    ctx.sendJson(404, Map.of("error", "no backtest result"));
                    return;
                }
                var json = java.nio.file.Files.readString(f);
                ctx.sendJson(200, com.jujin.freeway.commons.json.JsonUtils.parse(json));
            } catch (Exception e) { error(ctx, e); }
        }
    }
}
