package com.jujin.agent.web.handler;

import com.jujin.agent.analysis.StrategyHealthService;
import com.jujin.agent.analysis.event.BacktestEventBridge;
import com.jujin.agent.data.SectorRSService;
import com.jujin.agent.data.StoragePaths;
import com.jujin.agent.quant.BatchScoringService;
import com.jujin.agent.quant.SectorHeatService;
import com.jujin.agent.quant.backtest.BacktestEngine;
import com.jujin.agent.quant.backtest.BacktestConfig;
import com.jujin.agent.quant.backtest.BacktestSerializer;
import com.jujin.agent.quant.backtest.KlineMarketDataAccessFactory;
import com.jujin.agent.quant.backtest.PortfolioManagerImpl;
import com.jujin.agent.quant.backtest.ScoringSignalProviderFactory;
import com.jujin.agent.quant.backtest.StrategyParams;
import com.jujin.agent.quant.backtest.TimingGate;
import com.jujin.agent.quant.strategy.StrategyPlugin;
import com.jujin.agent.web.ApiException;
import com.jujin.agent.web.ApiSupport;
import com.jujin.freeway.commons.logging.JULFileHandler;
import com.jujin.freeway.http.HttpContext;
import com.jujin.freeway.http.route.RouteHandler;
import com.jujin.freeway.ioc.annotation.Inject;
import com.jujin.freeway.ioc.event.EventBus;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import static com.jujin.agent.web.ApiSupport.badRequest;
import static com.jujin.agent.web.ApiSupport.dblParam;
import static com.jujin.agent.web.ApiSupport.intParam;
import static com.jujin.agent.web.ApiSupport.pathVar;
import static com.jujin.agent.web.ApiSupport.queryParam;
import static com.jujin.agent.quant.backtest.TimingGate.exemptStrategy;

/**
 * Batch 回测编排 HTTP handlers — 回测启动/进度/结果查询（原 AnalysisBatchHandlers Backtest 段）。
 */
public final class AnalysisBacktestRunHandlers {

    private static final Logger LOG = LoggerFactory.getLogger(AnalysisBacktestRunHandlers.class);

    private AnalysisBacktestRunHandlers() {}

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
        private final EventBus eventBus;
        private final List<StrategyPlugin> strategyPlugins;
        private final StrategyHealthService strategyHealth;
        private final Path appDir;

        public BacktestRun(@Inject BacktestEngine engine,
                           @Inject BacktestSerializer serializer,
                           @Inject SectorRSService sectorRSService,
                           @Inject com.jujin.agent.quant.SectorHeatService sectorHeatService,
                           @Inject BatchScoringService batchService,
                           @Inject ScoringSignalProviderFactory scoringSignalProviderFactory,
                           @Inject KlineMarketDataAccessFactory klineMarketDataAccessFactory,
                           @Inject EventBus eventBus,
                           @Inject List<StrategyPlugin> strategyPlugins,
                           @Inject StrategyHealthService strategyHealth,
                           @Inject("appDir") Path appDir) {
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
                .collect(java.util.stream.Collectors.joining(", "));
        }

        @Override public void handle(HttpContext ctx) throws Exception {
            if (batchService.isRunning()) {
                throw new ApiException(409, "批量评分正在运行，请稍后再试");
            }
            // 任务启动标志：异步任务接手信号量后由任务 finally 释放；
            // 启动前抛异常（未知策略/initProgress 失败等）则由 catch 释放，防泄漏。
            var backtestTaskStarted = new AtomicBoolean(false);
            try {
                String strategyId = queryParam(ctx, "strategy", "momentum");
                int topN = intParam(ctx, "topN", 30);
                // 市场择时门控阈值（CLI: --timing5 满仓 / --timing3 半仓 / --timing1 谨慎）
                double timing5 = dblParam(ctx, "timing5", 75);
                double timing3 = dblParam(ctx, "timing3", 60);
                double timing1 = dblParam(ctx, "timing1", 45);
                String startStr = queryParam(ctx, "start");
                if (startStr == null || startStr.isBlank()) {
                    throw badRequest("缺少 start 参数（YYYY-MM-DD）");
                }
                String endStr = queryParam(ctx, "end", LocalDate.now().toString());
                double capital;
                try {
                    capital = Double.parseDouble(queryParam(ctx, "capital", "1000000"));
                } catch (NumberFormatException e) {
                    throw badRequest("capital 必须是数字");
                }
                if (!Double.isFinite(capital) || capital <= 0) {
                    throw badRequest("capital 必须为正的有限数");
                }
                LocalDate start, end;
                try {
                    start = LocalDate.parse(startStr);
                    end = LocalDate.parse(endStr);
                } catch (java.time.format.DateTimeParseException e) {
                    throw badRequest("start/end 格式必须为 YYYY-MM-DD");
                }
                if (!end.isAfter(start)) {
                    throw badRequest("end 必须晚于 start");
                }
                if (!BACKTEST_SLOTS.tryAcquire()) {
                    throw new ApiException(429,
                        "回测并发已达上限（" + MAX_CONCURRENT_BACKTESTS + " 个），请稍后再试");
                }
                var plugin = resolvePlugin(strategyId);
                if (plugin == null) {
                    // 修复：参数错误返回 400（旧实现抛 IAE 被统一映射为 500）
                    throw badRequest(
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
                // 形态还原门控阈值 — 逐次回测可传（不重编译即可标定）：
                // baseMin / bearMin / strikeMin / roadmapLowMax / roadmapHighMin
                var overrides = new java.util.LinkedHashMap<String, Double>();
                for (String key : new String[]{"baseMin", "bearMin", "strikeMin",
                        "roadmapLowMax", "roadmapHighMin"}) {
                    double v = dblParam(ctx, key, -1);
                    if (v >= 0) overrides.put(key, v);
                }

                var config = new BacktestConfig(
                    start, end, capital,
                    BacktestConfig.DEFAULT_STAMP_TAX,
                    BacktestConfig.DEFAULT_COMMISSION,
                    BacktestConfig.DEFAULT_SLIPPAGE,
                    plugin.benchmarkCode(),
                    BacktestConfig.DEFAULT_MIN_COMMISSION,
                    BacktestConfig.DEFAULT_TRANSFER_FEE,
                    overrides);

                var provider = scoringSignalProviderFactory.create(plugin, overrides).withAppDir(appDir);
                // 市场择时门控：value 逆向逻辑豁免（弱市正是买入时）
                var signalProvider = exemptStrategy(plugin.id())
                    ? provider
                    : provider.withTimingGate(new TimingGate(timing5, timing3, timing1));
                // 修复：用规范化 id 判断逆向模式 — 旧实现用原始请求串比较，
                // "VALUE"/"valuecontrarian" 解析到 value 插件但 contrarian=false，
                // 价值策略静默丢失逆向加仓倍率（deployMultiplier），回测结果随请求拼写变化。
                boolean contrarian = "value".equals(plugin.id());
                var portfolio = new PortfolioManagerImpl(config.initialCapital(),
                    // 用规范化插件 id 取默认 — 旧版拿原始请求别名查表，
                    // "VALUE" 拼写会落到默认档（singleMaxPct 随请求大小写漂移）。
                    StrategyParams.defaultsFor(plugin.id()).trade().singleMaxPct() / 100.0,
                    StrategyParams.defaultsFor(plugin.id()).trade().cashBufferPct() / 100.0,
                    contrarian);

                // 每个回测独立实例 + 独立进度跟踪，支持并发
                int totalDays = (int) ChronoUnit.DAYS.between(start, end);
                String runId = BacktestEngine.initProgress(strategyId, totalDays);

                ctx.sendJson(202, Map.of(
                    "status", "started",
                    "strategy", strategyId,
                    "runId", runId,
                    "totalDays", totalDays));

                Thread.ofVirtual().name("backtest-" + runId).start(() -> {
                    var btLogger = java.util.logging.Logger.getLogger("com.jujin.agent.quant.backtest");
                    JULFileHandler btHandler = null;
                    var bridge = new BacktestEventBridge(runId, eventBus);
                    try {
                        // 为本次回测创建独立日志文件
                        var ts = LocalDateTime.now()
                            .format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"));
                        var logPath = StoragePaths.root().resolve("logs")
                            .resolve("backtest-" + strategyId + "-" + ts + ".log");
                        java.nio.file.Files.createDirectories(logPath.getParent());
                        btHandler = new JULFileHandler(logPath.toString(),
                            104857600L, 30, true, 250L);
                        btHandler.setLevel(java.util.logging.Level.ALL);
                        btLogger.addHandler(btHandler);

                        var md = klineMarketDataAccessFactory.create();
                        md.preloadRange(start, end);
                        var dayCounter = new java.util.concurrent.atomic.AtomicInteger(0);
                        var result = engine.run(config, signalProvider, md, portfolio,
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
                ApiSupport.fail(ctx, e);
            }
        }
    }

    /**
     * GET /api/backtest/progress?runId=xxx — 查看回测进度。
     *
     * <p>按 runId 查询 {@code BacktestEngine} 中的进度快照，
     * 返回 {running, strategyId, currentDay, totalDays, date}。
     *
     * <p>进度信息由 VT 内的每日回调 {@link BacktestEngine#updateProgress} 更新。
     */
    public static final class BacktestProgress implements RouteHandler {
        public BacktestProgress() {}
        @Override public void handle(HttpContext ctx) throws Exception {
            String runId = queryParam(ctx, "runId", "");
            var p = BacktestEngine.getProgress(runId);
            var m = new java.util.LinkedHashMap<String, Object>();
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
                var logFile = StoragePaths.root().resolve(StoragePaths.OUTPUTS_BACKTEST).resolve("log.jsonl");
                if (!java.nio.file.Files.exists(logFile)) {
                    ctx.sendJson(200, Map.of("results", List.of()));
                    return;
                }
                // 反向 seek 只读末尾部分，每条日志约 200 字节，64KB 可覆盖约 300 条
                var results = readTailLines(logFile, limit);
                ctx.sendJson(200, Map.of("results", results));
            } catch (Exception e) { ApiSupport.fail(ctx, e); }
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
     * 由 {@code BacktestSerializer#persist} 生成）。
     * 未命中时回退到 {@code latest_result.json}。
     */
    public static final class BacktestResultGet implements RouteHandler {
        public BacktestResultGet() {}
        @Override public void handle(HttpContext ctx) throws Exception {
            try {
                String runId = com.jujin.agent.web.ApiSupport.pathVar(ctx, "runId");
                var dir = StoragePaths.root().resolve(StoragePaths.OUTPUTS_BACKTEST);
                if (!java.nio.file.Files.exists(dir)) {
                    throw new ApiException(404, "回测结果目录不存在");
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
                        throw new ApiException(404, "未找到 runId=" + runId + " 的回测结果");
                    }
                }
            } catch (Exception e) { ApiSupport.fail(ctx, e); }
        }
    }

    /** GET /api/backtest/latest — 读取最近回测结果（按策略分文件，取 mtime 最新）。 */
    public static final class BacktestLatest implements RouteHandler {
        public BacktestLatest() {}
        @Override public void handle(HttpContext ctx) throws Exception {
            try {
                // 与 serializer 写入路径同源（StoragePaths.root()），自定义存储根下不再 404
                var dir = StoragePaths.root().resolve(StoragePaths.OUTPUTS_BACKTEST);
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
                    throw new ApiException(404, "暂无回测结果");
                }
                var json = java.nio.file.Files.readString(f);
                ctx.sendJson(200, com.jujin.freeway.commons.json.JsonUtils.parse(json));
            } catch (Exception e) { ApiSupport.fail(ctx, e); }
        }
    }
}
