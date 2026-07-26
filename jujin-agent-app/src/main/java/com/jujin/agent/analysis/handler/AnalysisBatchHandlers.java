package com.jujin.agent.analysis.handler;

import com.jujin.agent.data.StoragePaths;
import com.jujin.agent.strategy.BatchDiagnosisService;
import com.jujin.agent.strategy.FactorPrecomputeService;
import com.jujin.agent.strategy.PrecomputeGlobals;
import com.jujin.agent.strategy.RecommendationService;
import com.jujin.agent.strategy.SectorHeatService;
import com.jujin.agent.strategy.StrategyDef;
import com.jujin.agent.strategy.TechPrecomputeService;
import com.jujin.agent.strategy.StrategyWeights;
import com.jujin.agent.backtest.BacktestEngine;
import com.jujin.agent.backtest.BacktestConfig;
import com.jujin.agent.backtest.BacktestSerializer;
import com.jujin.agent.backtest.KlineMarketDataAccess;
import com.jujin.agent.backtest.PortfolioManagerImpl;
import com.jujin.agent.backtest.MultiStrategySignalProvider;
import com.jujin.agent.backtest.ScoringSignalProvider;
import com.jujin.agent.backtest.ScoringSignalProvider;
import com.jujin.agent.backtest.StrategyParams;
import com.jujin.agent.backtest.trade.MomentumStrategy;
import com.jujin.agent.backtest.trade.GarpStrategy;
import com.jujin.agent.backtest.trade.ValueStrategy;
import com.jujin.agent.backtest.trade.MultiStrategyConfig;
import com.jujin.agent.backtest.trade.TradingStrategy;
import com.jujin.agent.data.SectorRSService;
import com.jujin.agent.data.StockInfoIndex;
import com.jujin.agent.data.db.BacktestResultStore;
import com.jujin.agent.data.db.PrecomputedFactorStore;
import com.jujin.agent.data.Market;
import com.jujin.freeway.commons.logging.JULFileHandler;
import com.jujin.agent.data.db.FinDataStore;
import com.jujin.agent.data.db.KlineStore;
import com.jujin.freeway.http.HttpContext;
import com.jujin.freeway.http.route.RouteHandler;
import com.jujin.freeway.ioc.annotation.Inject;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static com.jujin.agent.data.DataUtils.intParam;
import static com.jujin.agent.data.DataUtils.queryParam;

/**
 * Batch diagnosis route handlers — scoring, status, and query.
 */
public final class AnalysisBatchHandlers {

    private static final Logger LOG = LoggerFactory.getLogger(AnalysisBatchHandlers.class);

    private AnalysisBatchHandlers() {}

    /** POST /api/batch/run — 触发一次全量评分。 */
    public static final class BatchRun implements RouteHandler {
        private final BatchDiagnosisService service;
        public BatchRun(@Inject BatchDiagnosisService service) { this.service = service; }
        @Override public void handle(HttpContext ctx) throws Exception {
            try {
                if (service.isRunning()) {
                    ctx.sendJson(409, Map.of("error", "already running"));
                    return;
                }
                var result = service.run();
                ctx.sendJson(200, result.toJson());
            } catch (Exception e) {
                ctx.sendJson(500, Map.of("error", e.getMessage()));
            }
        }
    }

    /** GET /api/batch/status — 查看运行状态。 */
    public static final class BatchStatus implements RouteHandler {
        private final BatchDiagnosisService service;
        public BatchStatus(@Inject BatchDiagnosisService service) { this.service = service; }
        @Override public void handle(HttpContext ctx) throws Exception {
            try {
                var status = service.getLastStatus();
                var m = status.toJson();
                m.put("running", service.isRunning());
                ctx.sendJson(200, m);
            } catch (Exception e) {
                ctx.sendJson(500, Map.of("error", e.getMessage()));
            }
        }
    }

    /** GET /api/batch/scores — 查询评分结果。 */
    public static final class BatchScores implements RouteHandler {
        private final BatchDiagnosisService service;
        public BatchScores(@Inject BatchDiagnosisService service) { this.service = service; }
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
            } catch (Exception e) {
                ctx.sendJson(500, Map.of("error", e.getMessage()));
            }
        }
    }

    /** DELETE /api/batch — 取消运行中的评分。 */
    public static final class BatchStop implements RouteHandler {
        private final BatchDiagnosisService service;
        public BatchStop(@Inject BatchDiagnosisService service) { this.service = service; }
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
            } catch (Exception e) {
                ctx.sendJson(500, Map.of("error", e.getMessage()));
            }
        }
    }

    /**
     * POST /api/batch/calibrate — 已废弃。
     * 4 维权重校准被因子权重模型取代。因子权重编码投资哲学,非可自动调优参数。
     */
    @Deprecated
    public static final class BatchCalibrate implements RouteHandler {
        public BatchCalibrate() {}
        @Override public void handle(HttpContext ctx) throws Exception {
            ctx.sendJson(400, Map.of(
                "error", "calibration deprecated",
                "reason", "4-dim weight calibration replaced by factor-weight model",
                "migration", "factor weights encode investment philosophy and are not auto-tunable"));
        }
    }

    /**
     * POST /api/precompute/run — 运行全市场因子预计算。
     *
     * <p>流程：检查 running → 202 Accepted → 异步 VT 执行。
     * CLI 通过轮询 GET /api/precompute/status 查看进度。
     */
    public static final class PrecomputeRun implements RouteHandler {
        private final FactorPrecomputeService precomputeService;
        public PrecomputeRun(@Inject FactorPrecomputeService precomputeService) {
            this.precomputeService = precomputeService;
        }
        @Override public void handle(HttpContext ctx) throws Exception {
            try {
                String fromStr = queryParam(ctx, "from", LocalDate.now().minusYears(3).toString());
                String toStr = queryParam(ctx, "to", LocalDate.now().toString());
                var from = LocalDate.parse(fromStr);
                var to = LocalDate.parse(toStr);

                // 先检查是否正在运行（防重复提交）
                var p = precomputeService.getProgress();
                if (p.running()) {
                    ctx.sendJson(409, Map.of("error", "预计算正在运行中，请等待完成后再试"));
                    return;
                }

                // 202 Accepted + 异步 VT 执行，HTTP 请求不阻塞
                ctx.sendJson(202, Map.of(
                    "status", "started",
                    "from", from.toString(),
                    "to", to.toString(),
                    "message", "预计算已启动，请等待完成"));
                Thread.ofVirtual().name("precompute-run").start(() -> {
                    try {
                        precomputeService.precomputeAll(from, to);
                    } catch (Exception e) {
                        LOG.error("Precompute failed", e);
                    }
                });
            } catch (Exception e) {
                ctx.sendJson(500, Map.of("error", e.getMessage()));
            }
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
            } catch (Exception e) {
                ctx.sendJson(500, Map.of("error", e.getMessage()));
            }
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
            } catch (Exception e) {
                ctx.sendJson(500, Map.of("error", e.getMessage()));
            }
        }
    }

    /** POST /api/precompute/factor — 只算策略因子。 */
    public static final class PrecomputeFactor implements RouteHandler {
        private final FactorPrecomputeService precomputeService;
        public PrecomputeFactor(@Inject FactorPrecomputeService precomputeService) {
            this.precomputeService = precomputeService;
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
                    try { precomputeService.precomputeAllStockFactors(from, to); }
                    catch (Exception e) { LOG.error("Factor precompute failed", e); }
                });
            } catch (Exception e) { ctx.sendJson(500, Map.of("error", e.getMessage())); }
        }
    }

    /** POST /api/precompute/tech — 只算技术指标。 */
    public static final class PrecomputeTech implements RouteHandler {
        private final TechPrecomputeService techPrecomputeService;
        public PrecomputeTech(@Inject TechPrecomputeService techPrecomputeService) {
            this.techPrecomputeService = techPrecomputeService;
        }
        @Override public void handle(HttpContext ctx) throws Exception {
            try {
                String fromStr = queryParam(ctx, "from", LocalDate.now().minusYears(3).toString());
                String toStr = queryParam(ctx, "to", LocalDate.now().toString());
                var from = LocalDate.parse(fromStr); var to = LocalDate.parse(toStr);
                ctx.sendJson(202, Map.of("status","started","from",from.toString(),"to",to.toString()));
                Thread.ofVirtual().name("precompute-tech").start(() -> {
                    try { techPrecomputeService.precomputeAll(from, to); }
                    catch (Exception e) { LOG.error("Tech precompute failed", e); }
                });
            } catch (Exception e) { ctx.sendJson(500, Map.of("error", e.getMessage())); }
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
            } catch (Exception e) { ctx.sendJson(500, Map.of("error", e.getMessage())); }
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
            } catch (Exception e) { ctx.sendJson(500, Map.of("error", e.getMessage())); }
        }
    }

    /**
     * POST /api/backtest/run — 运行策略回测。
     *
     * <p>流程：初始化参数 → initProgress 获取 runId → 202 → VT 执行。
     * VT 内部流程：
     * <ol>
     *   <li>new KlineMarketDataAccess（独立实例，互不干扰）</li>
     *   <li>preloadRange 预加载市场上下文到内存</li>
     *   <li>engine.run() 逐日推进，每日回调 updateProgress</li>
     *   <li>serializer.persist() 写入 JSON 文件</li>
     *   <li>saveResult() 写入 H2 BacktestResultStore</li>
     *   <li>finally finishProgress 清理进度</li>
     * </ol>
     *
     * <p>每个回测独立实例 + 独立进度跟踪，支持多 VT 并发。
     */
    public static final class BacktestRun implements RouteHandler {
        private final BacktestEngine engine;
        private final BacktestSerializer serializer;
        private final StockInfoIndex stockInfoIndex;
        private final KlineStore klineStore;
        private final FinDataStore finDataStore;
        private final SectorHeatService sectorHeatService;
        private final SectorRSService sectorRSService;
        private final PrecomputedFactorStore precomputedStore;
        private final BacktestResultStore resultStore;
        private final BatchDiagnosisService batchService;

        public BacktestRun(@Inject BacktestEngine engine,
                           @Inject BacktestSerializer serializer,
                           @Inject StockInfoIndex stockInfoIndex,
                           @Inject KlineStore klineStore,
                           @Inject FinDataStore finDataStore,
                           @Inject SectorHeatService sectorHeatService,
                           @Inject SectorRSService sectorRSService,
                           @Inject PrecomputedFactorStore precomputedStore,
                           @Inject BacktestResultStore resultStore,
                           @Inject BatchDiagnosisService batchService) {
            this.engine = engine;
            this.serializer = serializer;
            this.stockInfoIndex = stockInfoIndex;
            this.klineStore = klineStore;
            this.finDataStore = finDataStore;
            this.sectorHeatService = sectorHeatService;
            this.sectorRSService = sectorRSService;
            this.precomputedStore = precomputedStore;
            this.resultStore = resultStore;
            this.batchService = batchService;
        }

        @Override public void handle(HttpContext ctx) throws Exception {
            if (batchService.isRunning()) {
                ctx.sendJson(409, Map.of("error", "批量评分正在运行，请稍后再试"));
                return;
            }
            try {
                String strategyId = queryParam(ctx, "strategy", "momentum");
                String style = queryParam(ctx, "style", "balanced");
                int topN = intParam(ctx, "topN", 30);
                String startStr = queryParam(ctx, "start", "2025-01-01");
                String endStr = queryParam(ctx, "end", LocalDate.now().toString());
                double capital = Double.parseDouble(queryParam(ctx, "capital", "1000000"));

                var tradingStrategy = switch (strategyId.toLowerCase()) {
                    case "value", "valuecontrarian" -> new ValueStrategy(
                        StrategyParams.defaultsFor("value").trade(),
                        StrategyParams.defaultsFor("value").timing(),
                        sectorRSService);
                    case "garp", "growth" -> new GarpStrategy();
                    case "momentum", "mom" -> new MomentumStrategy(
                        StrategyParams.momentum().trade(),
                        StrategyParams.momentum().timing());
                    case "multi" -> null;  // 多策略 — 后面单独处理
                    default -> throw new IllegalArgumentException(
                        "未知策略: " + strategyId + " (可选: momentum, value, garp, multi)");
                };

                // ── 多策略模式 ──
                if ("multi".equalsIgnoreCase(strategyId)) {
                    var start = LocalDate.parse(startStr);
                    var end = LocalDate.parse(endStr);
                    var multiCfg = switch (style.toLowerCase()) {
                        case "conservative" -> MultiStrategyConfig.conservative();
                        case "aggressive"  -> MultiStrategyConfig.aggressive();
                        default            -> MultiStrategyConfig.balanced();
                    };

                    var strategies = Map.<StrategyDef, TradingStrategy>of(
                        StrategyDef.VALUE, new ValueStrategy(
                            StrategyParams.value().trade(), StrategyParams.value().timing(), sectorRSService),
                        StrategyDef.GARP, new GarpStrategy(
                            StrategyParams.garp().trade(), StrategyParams.garp().timing()),
                        StrategyDef.MOMENTUM, new MomentumStrategy(
                            StrategyParams.momentum().trade(), StrategyParams.momentum().timing()));

                    var provMap = Map.<StrategyDef, ScoringSignalProvider>of(
                        StrategyDef.VALUE, new ScoringSignalProvider(strategies.get(StrategyDef.VALUE),
                            stockInfoIndex, klineStore, finDataStore, sectorHeatService, precomputedStore),
                        StrategyDef.GARP, new ScoringSignalProvider(strategies.get(StrategyDef.GARP),
                            stockInfoIndex, klineStore, finDataStore, sectorHeatService, precomputedStore),
                        StrategyDef.MOMENTUM, new ScoringSignalProvider(strategies.get(StrategyDef.MOMENTUM),
                            stockInfoIndex, klineStore, finDataStore, sectorHeatService, precomputedStore));

                    var multiProvider = new MultiStrategySignalProvider(multiCfg, strategies, provMap);
                    var multiBench = "000905";  // 中证500 作为多策略基准
                    var multiConfig = new BacktestConfig(start, end, capital,
                        BacktestConfig.DEFAULT_STAMP_TAX, BacktestConfig.DEFAULT_COMMISSION,
                        BacktestConfig.DEFAULT_SLIPPAGE, multiBench,
                        BacktestConfig.DEFAULT_MIN_COMMISSION);
                    var portfolio = new PortfolioManagerImpl(capital, 0.20, 0.05, false);

                    int totalDays = (int) java.time.temporal.ChronoUnit.DAYS.between(start, end);
                    String runId = BacktestEngine.initProgress("multi-" + style, totalDays);
                    ctx.sendJson(202, Map.of("status", "started", "strategy", "multi", "style", style,
                        "runId", runId, "totalDays", totalDays));

                    Thread.ofVirtual().name("backtest-" + runId).start(() -> {
                        var marketData = new KlineMarketDataAccess(klineStore, stockInfoIndex, sectorHeatService, multiBench, precomputedStore);
                        marketData.preloadRange(start, end);
                        var result = engine.run(multiConfig, multiProvider, marketData, portfolio);
                        serializer.persist(result);
                        saveResult(runId, "multi-" + style, start, end, multiConfig, result);
                        BacktestEngine.finishProgress(runId);
                    });
                    return;
                }
                var start = LocalDate.parse(startStr);
                var end = LocalDate.parse(endStr);
                var def = tradingStrategy.definition();
                var config = new BacktestConfig(
                    start, end, capital,
                    BacktestConfig.DEFAULT_STAMP_TAX,
                    BacktestConfig.DEFAULT_COMMISSION,
                    BacktestConfig.DEFAULT_SLIPPAGE,
                    def.benchmarkCode(),
                    BacktestConfig.DEFAULT_MIN_COMMISSION);

                var provider = new ScoringSignalProvider(tradingStrategy, stockInfoIndex,
                    klineStore, finDataStore, sectorHeatService, precomputedStore);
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
                    var btLogger = java.util.logging.Logger.getLogger("com.jujin.agent.backtest");
                    JULFileHandler btHandler = null;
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

                        var md = new KlineMarketDataAccess(klineStore, stockInfoIndex,
                            sectorHeatService, def.benchmarkCode(), precomputedStore);
                        md.preloadRange(start, end);
                        var dayCounter = new java.util.concurrent.atomic.AtomicInteger(0);
                        var result = engine.run(config, provider, md, portfolio,
                            d -> BacktestEngine.updateProgress(runId,
                                dayCounter.incrementAndGet(), d.toString()));
                        serializer.persist(result);
                        saveResult(runId, strategyId, start, end, config, result);
                        LOG.info("Backtest done: runId={}, return={}",
                            runId, result.metrics().totalReturn());
                    } catch (Exception e) {
                        LOG.error("Backtest failed runId={}", runId, e);
                    } finally {
                        if (btHandler != null) {
                            btLogger.removeHandler(btHandler);
                            btHandler.close();
                        }
                        BacktestEngine.finishProgress(runId);
                    }
                });
            } catch (Exception e) {
                ctx.sendJson(500, Map.of("error", e.getMessage()));
            }
        }

        /**
         * 回测完成后持久化到 H2 — 供后续按 runId/策略/时间查询。
         * records 序列化为 JSON 存储到 records_json 字段，
         * 包含每日净值/持仓/订单序列，用于前端图表展示。
         */
        private void saveResult(String runId, String strategyId, LocalDate start, LocalDate end,
                                 BacktestConfig config,
                                 com.jujin.agent.backtest.BacktestResult result) {
            try {
                var m = result.metrics();
                var recordsJson = result.records().stream()
                    .map(r -> r.toJson(config.initialCapital()))
                    .collect(java.util.stream.Collectors.toList());
                String json = com.jujin.freeway.commons.json.JsonUtils.stringify(recordsJson);
                String params = "{\"topN\":" + 0 + "}"; // topN not available here, could add to config
                resultStore.save(new BacktestResultStore.BacktestResultRow(
                    runId, strategyId, start, end, config.initialCapital(), params,
                    m.totalReturn(), m.annualizedReturn(), m.benchmarkReturn(), m.alpha(),
                    m.sharpe(), m.sortino(), m.maxDrawdown(), m.calmar(), m.winRate(),
                    m.totalPeriods(), m.totalTrades(), json, null));
            } catch (Exception e) {
                LOG.warn("Failed to save backtest result: {}", e.getMessage());
            }
        }
    }

    /**
     * GET /api/backtest/progress?runId=xxx — 查看回测进度。
     *
     * <p>按 runId 查询 {@link BacktestEngine#allProgress} 中的进度快照，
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
            var p = com.jujin.agent.backtest.BacktestEngine.getProgress(runId);
            var m = new LinkedHashMap<String, Object>();
            m.put("running", p.running());
            m.put("strategyId", p.strategyId());
            m.put("currentDay", p.currentDay());
            m.put("totalDays", p.totalDays());
            m.put("date", p.date());
            ctx.sendJson(200, m);
        }
    }

    /** GET /api/backtest/results — 查看最近回测结果列表。 */
    public static final class BacktestResultsList implements RouteHandler {
        private final BacktestResultStore store;
        public BacktestResultsList(@Inject BacktestResultStore store) { this.store = store; }
        @Override public void handle(HttpContext ctx) throws Exception {
            try {
                int limit = com.jujin.agent.data.DataUtils.intParam(ctx, "limit", 20);
                var list = store.listRecent(limit);
                ctx.sendJson(200, Map.of("results", list));
            } catch (Exception e) {
                ctx.sendJson(500, Map.of("error", e.getMessage()));
            }
        }
    }

    /** GET /api/backtest/results/{runId} — 按 runId 查看完整回测结果。 */
    public static final class BacktestResultGet implements RouteHandler {
        private final BacktestResultStore store;
        public BacktestResultGet(@Inject BacktestResultStore store) { this.store = store; }
        @Override public void handle(HttpContext ctx) throws Exception {
            try {
                String runId = com.jujin.agent.data.DataUtils.pathVar(ctx, "runId");
                var row = store.get(runId);
                if (row.isEmpty()) {
                    ctx.sendJson(404, Map.of("error", "not found"));
                    return;
                }
                ctx.sendJson(200, row.get());
            } catch (Exception e) {
                ctx.sendJson(500, Map.of("error", e.getMessage()));
            }
        }
    }

    /** GET /api/batch/weights — 查看当前有效权重。 */
    public static final class WeightsStatus implements RouteHandler {
        public WeightsStatus() {}
        @Override public void handle(HttpContext ctx) throws Exception {
            var resp = new LinkedHashMap<String, Object>();
            for (var def : StrategyDef.values()) {
                var m = new LinkedHashMap<String, Object>();
                m.put("builtin", java.util.Arrays.toString(def.weights()));
                var cal = StrategyWeights.load(def.id());
                if (cal.isPresent()) {
                    m.put("calibrated", java.util.Arrays.toString(cal.get().weights()));
                    m.put("calibratedSharpe", cal.get().sharpe());
                    m.put("calibratedAt", cal.get().calibratedAt().toString());
                    m.put("candidates", cal.get().candidates());
                } else {
                    m.put("calibrated", "none");
                }
                m.put("effective", java.util.Arrays.toString(def.effectiveWeights()));
                resp.put(def.id(), m);
            }
            ctx.sendJson(200, resp);
        }
    }

    /** POST /api/batch/weights/reset — 重置某策略权重到内置默认值。 */
    public static final class WeightsReset implements RouteHandler {
        public WeightsReset() {}
        @Override public void handle(HttpContext ctx) throws Exception {
            String strategy = queryParam(ctx, "strategy", "");
            if (strategy.isBlank()) {
                ctx.sendJson(400, Map.of("error", "strategy parameter required"));
                return;
            }
            StrategyWeights.reset(StrategyDef.fromId(strategy).id());
            ctx.sendJson(200, Map.of("status", "reset", "strategy", strategy));
        }
    }

    /** GET /api/backtest/latest — 读取最近回测结果。 */
    public static final class BacktestLatest implements RouteHandler {
        public BacktestLatest() {}
        @Override public void handle(HttpContext ctx) throws Exception {
            try {
                var f = java.nio.file.Path.of(
                    System.getProperty("user.home"), ".jujin-agent", "outputs", "backtest", "latest_result.json");
                if (!java.nio.file.Files.exists(f)) {
                    ctx.sendJson(404, Map.of("error", "no backtest result"));
                    return;
                }
                var json = java.nio.file.Files.readString(f);
                ctx.sendJson(200, com.jujin.freeway.commons.json.JsonUtils.parse(json));
            } catch (Exception e) {
                ctx.sendJson(500, Map.of("error", e.getMessage()));
            }
        }
    }
}
