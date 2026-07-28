package com.jujin.agent.analysis.handler;

import com.jujin.agent.data.StoragePaths;
import com.jujin.agent.strategy.BatchDiagnosisService;
import com.jujin.agent.strategy.FactorPrecomputeService;
import com.jujin.agent.strategy.PrecomputeGlobals;
import com.jujin.agent.strategy.RecommendationService;
import com.jujin.agent.strategy.StrategyDef;
import com.jujin.agent.strategy.TechPrecomputeService;
import com.jujin.agent.strategy.StrategyWeights;
import com.jujin.agent.backtest.BacktestEngine;
import com.jujin.agent.backtest.BacktestConfig;
import com.jujin.agent.backtest.BacktestSerializer;
import com.jujin.agent.backtest.PortfolioManagerImpl;
import com.jujin.agent.backtest.MultiStrategySignalProvider;
import com.jujin.agent.backtest.ScoringSignalProvider;
import com.jujin.agent.backtest.ScoringSignalProviderFactory;
import com.jujin.agent.backtest.KlineMarketDataAccessFactory;
import com.jujin.agent.backtest.StrategyParams;
import com.jujin.agent.backtest.trade.MomentumStrategy;
import com.jujin.agent.backtest.trade.GarpStrategy;
import com.jujin.agent.backtest.trade.ValueStrategy;
import com.jujin.agent.backtest.trade.MultiStrategyConfig;
import com.jujin.agent.backtest.trade.TradingStrategy;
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

import static com.jujin.agent.data.DataUtils.intParam;
import static com.jujin.agent.data.DataUtils.queryParam;

/**
 * Batch diagnosis route handlers — scoring, status, and query.
 */
public final class AnalysisBatchHandlers {

    private static final Logger LOG = LoggerFactory.getLogger(AnalysisBatchHandlers.class);

    private AnalysisBatchHandlers() {}

    private static void error(HttpContext ctx, Exception e) {
        try { ctx.sendJson(500, Map.of("error", e.getMessage())); } catch (java.io.IOException ignored) {}
    }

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
            } catch (Exception e) { error(ctx, e); }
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
            } catch (Exception e) { error(ctx, e); }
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
            } catch (Exception e) { error(ctx, e); }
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
            } catch (Exception e) { error(ctx, e); }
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
        private final BacktestEngine engine;
        private final BacktestSerializer serializer;
        private final SectorRSService sectorRSService;
        private final BatchDiagnosisService batchService;
        private final ScoringSignalProviderFactory scoringSignalProviderFactory;
        private final KlineMarketDataAccessFactory klineMarketDataAccessFactory;

        public BacktestRun(@Inject BacktestEngine engine,
                           @Inject BacktestSerializer serializer,
                           @Inject SectorRSService sectorRSService,
                           @Inject BatchDiagnosisService batchService,
                           @Inject ScoringSignalProviderFactory scoringSignalProviderFactory,
                           @Inject KlineMarketDataAccessFactory klineMarketDataAccessFactory) {
            this.engine = engine;
            this.serializer = serializer;
            this.sectorRSService = sectorRSService;
            this.batchService = batchService;
            this.scoringSignalProviderFactory = scoringSignalProviderFactory;
            this.klineMarketDataAccessFactory = klineMarketDataAccessFactory;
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
                        StrategyDef.VALUE, scoringSignalProviderFactory.create(strategies.get(StrategyDef.VALUE)),
                        StrategyDef.GARP, scoringSignalProviderFactory.create(strategies.get(StrategyDef.GARP)),
                        StrategyDef.MOMENTUM, scoringSignalProviderFactory.create(strategies.get(StrategyDef.MOMENTUM)));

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
                        try {
                            var marketData = klineMarketDataAccessFactory.create(multiBench);
                            marketData.preloadRange(start, end);
                            var result = engine.run(multiConfig, multiProvider, marketData, portfolio);
                            serializer.persist(result, runId);
                            BacktestEngine.finishProgress(runId);
                        } catch (Exception e) {
                            LOG.error("Backtest failed runId={}", runId, e);
                            BacktestEngine.failProgress(runId, e.getMessage());
                        }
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

                var provider = scoringSignalProviderFactory.create(tradingStrategy);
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

                        var md = klineMarketDataAccessFactory.create(def.benchmarkCode());
                        md.preloadRange(start, end);
                        var dayCounter = new java.util.concurrent.atomic.AtomicInteger(0);
                        var result = engine.run(config, provider, md, portfolio,
                            d -> BacktestEngine.updateProgress(runId,
                                dayCounter.incrementAndGet(), d.toString()));
                        serializer.persist(result, runId);
                        BacktestEngine.finishProgress(runId);
                        LOG.info("Backtest done: runId={}, return={}",
                            runId, result.metrics().totalReturn());
                    } catch (Exception e) {
                        LOG.error("Backtest failed runId={}", runId, e);
                        BacktestEngine.failProgress(runId, e.getMessage());
                    } finally {
                        if (btHandler != null) {
                            btLogger.removeHandler(btHandler);
                            btHandler.close();
                        }
                    }
                });
            } catch (Exception e) { error(ctx, e); }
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
                int limit = com.jujin.agent.data.DataUtils.intParam(ctx, "limit", 20);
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
                String runId = com.jujin.agent.data.DataUtils.pathVar(ctx, "runId");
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
                        // 回退: 查 latest_result.json
                        var latest = dir.resolve("latest_result.json");
                        if (java.nio.file.Files.exists(latest)) {
                            var json = java.nio.file.Files.readString(latest);
                            ctx.sendJson(200, com.jujin.freeway.commons.json.JsonUtils.parse(json));
                        } else {
                            ctx.sendJson(404, Map.of("error", "not found"));
                        }
                    }
                }
            } catch (Exception e) { error(ctx, e); }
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
            } catch (Exception e) { error(ctx, e); }
        }
    }
}
