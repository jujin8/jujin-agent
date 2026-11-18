package com.jujin.agent.web.handler;

import com.jujin.agent.analysis.StrategyHealthService;
import com.jujin.agent.analysis.event.BacktestEventBridge;
import com.jujin.agent.market.service.SectorRSService;
import com.jujin.agent.storage.StoragePaths;
import com.jujin.agent.quant.score.BatchScoringService;
import com.jujin.agent.quant.factor.SectorHeatService;
import com.jujin.agent.quant.backtest.TimingGate;
import com.jujin.agent.quant.contract.StrategyPlugin;
import com.jujin.agent.web.support.ApiException;
import com.jujin.agent.web.support.StrategyLookup;
import com.jujin.freeway.commons.logging.JULFileHandler;
import com.jujin.freeway.http.HttpExchange;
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

import static com.jujin.agent.web.support.ApiSupport.badRequest;
import static com.jujin.agent.web.support.ApiSupport.intParam;
import static com.jujin.agent.web.support.ApiSupport.pathVar;
import static com.jujin.agent.web.support.ApiSupport.queryParam;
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
     * <p>本类**只做参数解析与调用方策略**（批量评分占用检查、策略健康自检与回退、
     * 形态门控阈值覆盖），真正的编排在 {@code BacktestJobService}：
     *
     * <ol>
     *   <li>校验（日期/资金/区间上限/未知策略）→ 不合格返回带状态码的拒绝</li>
     *   <li>并发闸（服务内信号量，与 agent 触发的回测共用一个池）</li>
     *   <li>组装配置/信号源/择时门/组合管理器 —— **阈值默认值只有服务这一份**</li>
     *   <li>VT 逐日推进，进度回调推给 {@link BacktestEventBridge}</li>
     *   <li>结果持久化到 {@code outputs/backtest/}，可用
     *       {@code GET /api/backtest/results/{runId}} 精确查找</li>
     * </ol>
     *
     * <p>与 {@code BacktestAbility}（agent 触发）走的是**同一份编排**，区别只在
     * 进度出口（这里推 EventBus，那边推会话事件流）与结果文案。
     */
    public static final class BacktestRun implements RouteHandler {
        /** 回测并发上限 — 每次回测预加载全市场数据 + 独立日志文件（可达 100MB），
         *  无上限并发会内存/磁盘双耗尽（历史缺陷）。 */
        /** 回测的**唯一编排点** —— 校验、并发闸、阈值默认值、持久化都在服务里。 */
        private final com.jujin.agent.quant.backtest.BacktestJobService jobs;
        private final SectorRSService sectorRSService;
        private final com.jujin.agent.quant.factor.SectorHeatService sectorHeatService;
        private final BatchScoringService batchService;
        private final EventBus eventBus;
        /** 账户（决策账本按账户分区）。 */
        private final com.jujin.agent.web.support.RequestAccounts requestAccounts;
        private final List<StrategyPlugin> strategyPlugins;
        private final StrategyHealthService strategyHealth;
        /** 决策落库：**同步**写在引擎回调线程里（走事件总线会与 Completed 抢跑，实测踩到）。 */
        private final com.jujin.agent.analysis.event.BacktestLedgerWriter ledgerWriter;
        private final com.jujin.agent.judgment.LedgerBackfill ledgerBackfill;

        public BacktestRun(@Inject com.jujin.agent.quant.backtest.BacktestJobService jobs,
                           @Inject SectorRSService sectorRSService,
                           @Inject com.jujin.agent.quant.factor.SectorHeatService sectorHeatService,
                           @Inject BatchScoringService batchService,
                           @Inject EventBus eventBus,
                           @Inject List<StrategyPlugin> strategyPlugins,
                           @Inject StrategyHealthService strategyHealth,
                           @Inject com.jujin.agent.web.support.RequestAccounts requestAccounts,
                           @Inject com.jujin.agent.analysis.event.BacktestLedgerWriter ledgerWriter,
                           @Inject com.jujin.agent.judgment.LedgerBackfill ledgerBackfill) {
            this.jobs = jobs;
            this.sectorRSService = sectorRSService;
            this.sectorHeatService = sectorHeatService;
            this.batchService = batchService;
            this.eventBus = eventBus;
            this.strategyPlugins = strategyPlugins;
            this.strategyHealth = strategyHealth;
            this.requestAccounts = requestAccounts;
            this.ledgerWriter = ledgerWriter;
            this.ledgerBackfill = ledgerBackfill;
        }

        /**
         * 可选的 double 参数：**缺省或非法都返回 null**，交给服务用默认值。
         *
         * <p>为什么不用 {@code dblParam(ctx, key, 75)}：那样默认值就有两份来源
         * （这里一份、服务一份），而阈值直接决定回测结果是否可比 —— 只准有一个。
         */
        private static Double optDbl(HttpExchange ctx, String key) {
            String raw = queryParam(ctx, key, null);
            if (raw == null || raw.isBlank()) return null;
            try {
                return Double.parseDouble(raw.strip());
            } catch (NumberFormatException e) {
                return null;
            }
        }

        @Override public void handle(HttpExchange ctx) throws Exception {
            if (batchService.isRunning()) {
                throw new ApiException(409, "批量评分正在运行，请稍后再试");
            }
            // 回调运行在回测线程：账户必须在提交前捕获，不能在线程里再读 RequestContext。
            final String accountId = requestAccounts.id();
            // 任务启动标志：异步任务接手信号量后由任务 finally 释放；
            // 启动前抛异常（未知策略等）由全局 ErrorMapper 统一映射为错误响应。
            String strategyId = queryParam(ctx, "strategy", "momentum");
            // 持仓上限（HTTP 参数名沿用历史的 topN，与 TradeParams.topN / 批量评分的 topN 不是一回事）。
            // 缺省 = 不指定（用策略默认）；**非法或非正数直接 400** —— 以前这里默认 30 但根本没用，
            // 解析出来就丢了；若再用 intParam（解析失败回退默认值），"传错了"会被静默当成"没传"。
            Integer maxHoldings = null;
            String rawTopN = queryParam(ctx, "topN", null);
            if (rawTopN != null && !rawTopN.isBlank()) {
                try {
                    maxHoldings = Integer.parseInt(rawTopN.strip());
                } catch (NumberFormatException e) {
                    throw badRequest("topN 必须是整数（含义：最多持有几只）");
                }
                if (maxHoldings <= 0) {
                    throw badRequest("topN 必须为正数（含义：最多持有几只）");
                }
            }
            // 择时阈值：**不传 = 用 BacktestJobService 里的唯一默认值**
            //（此前这里另写了一份 75/60/45，与 Ability 那份是两套来源）
            Double timing5 = optDbl(ctx, "timing5");
            Double timing3 = optDbl(ctx, "timing3");
            Double timing1 = optDbl(ctx, "timing1");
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
            var plugin = StrategyLookup.resolve(strategyPlugins, strategyId);
            if (plugin == null) {
                // 修复：参数错误返回 400（旧实现抛 IAE 被统一映射为 500）
                throw badRequest(
                    "未知策略: " + strategyId + " (可选: " + StrategyLookup.ids(strategyPlugins) + ")");
            }
            // 自检处置: 静态错误 → 禁用 → 回退 VALUE（保证回测请求不中断）
            if (strategyHealth.isDisabled(plugin.id())) {
                LOG.warn("[backtest] 策略 {} 自检未通过被禁用, 回退 value", plugin.id());
                plugin = StrategyLookup.resolve(strategyPlugins, "value");
                if (plugin == null || strategyHealth.isDisabled(plugin.id())) {
                    throw new IllegalArgumentException("回退策略 value 不可用");
                }
            }
            // ── 编排交给 BacktestJobService（与 BacktestAbility 同一份实现）──
            // timing5/3/1 传 null = 用服务里的唯一默认值（此前这里另写了一份 75/60/45）
            final var bridges = new java.util.concurrent.ConcurrentHashMap<String,
                BacktestEventBridge>();
            var submitted = jobs.submit(
                new com.jujin.agent.quant.backtest.BacktestJobService.Request(
                    plugin.id(), start, end, capital, timing5, timing3, timing1, java.util.Map.of(),
                    maxHoldings),
                new com.jujin.agent.quant.backtest.BacktestJobService.Listener() {
                    @Override public void progress(String runId, LocalDate day,
                                                   int done, int total) {
                        bridgeOf(runId).progress(day, done);
                    }
                    @Override public void started(String runId, String strategyId, int totalDays,
                                                  java.time.LocalDate from,
                                                  java.time.LocalDate to) {
                        bridgeOf(runId).onStarted(strategyId, totalDays, from, to);
                        ledgerWriter.onStarted(runId, strategyId);
                    }

                    @Override public void ordersExecuted(String runId, java.time.LocalDate date,
                                                         java.util.List<com.jujin.agent.quant.backtest.trade.Order> orders,
                                                         java.util.Map<String, com.jujin.agent.quant.backtest.PortfolioManager.ExitFill> fills,
                                                         double nav, java.util.Map<String, Double> scores) {
                        bridgeOf(runId).onOrderExecuted(date, orders, fills, nav, scores);
                        // **同步写**：事件总线是异步派发，Completed 会先于成交事件到达
                        // （实测），那时回填扫不到任何行
                        ledgerWriter.onOrdersExecuted(accountId, runId, date, orders,
                            scores);
                    }

                    @Override public void completed(String runId,
                                                    com.jujin.agent.quant.backtest.BacktestResult r) {
                        bridgeOf(runId).onCompleted(r);
                    }

                    @Override public void done(String runId,
                               com.jujin.agent.quant.backtest.BacktestResult r,
                               long elapsed, int days) {
                        // 结果已由服务持久化；此时才发终态，CLI 取结果不会 404
                        bridgeOf(runId).publishCompleted();
                        // 写完就回填：此刻成交行已在库里（同步写），回测本身也有全部历史 K 线
                        try {
                            int wrote = ledgerWriter.finish(runId);
                            var filled = ledgerBackfill.run(accountId,
                                java.time.LocalDate.now().plusDays(400));
                            LOG.info("回测决策落库 {} 条，回填 {} 条", wrote, filled.filled());
                        } catch (RuntimeException ex) {
                            LOG.warn("回测决策回填失败: {}", ex.getMessage());
                        }
                    }
                    @Override public void failed(String runId, String error) {
                        bridgeOf(runId).failed(error);
                    }
                    private BacktestEventBridge bridgeOf(String runId) {
                        return bridges.computeIfAbsent(runId,
                            id -> new BacktestEventBridge(id, eventBus));
                    }
                });

            if (submitted instanceof com.jujin.agent.quant.backtest.BacktestJobService.Rejected r) {
                // 服务用状态码表达拒绝（400 参数 / 429 并发 / 503 未就绪），直接透传
                throw new ApiException(r.status(), r.message());
            }
            var ok = (com.jujin.agent.quant.backtest.BacktestJobService.Accepted) submitted;
            ctx.sendJson(202, Map.of(
                "status", "started",
                "strategy", ok.strategyId(),
                "runId", ok.runId(),
                "totalDays", ok.totalDays()));
        }
    }

    /** POST /api/backtest/cancel?runId=xxx — 请求取消仍在跑的回测。 */
    public static final class CancelBacktest implements RouteHandler {
        private final com.jujin.agent.quant.backtest.BacktestJobService jobs;
        public CancelBacktest(@Inject com.jujin.agent.quant.backtest.BacktestJobService jobs) {
            this.jobs = jobs;
        }
        @Override public void handle(HttpExchange ctx) throws Exception {
            String runId = queryParam(ctx, "runId", "");
            if (runId == null || runId.isBlank()) throw badRequest("缺少 runId");
            var run = jobs.status(runId);
            if (run == null) throw com.jujin.agent.web.support.ApiSupport.notFound(
                "没有这个回测 runId：" + runId);
            if (!jobs.cancel(runId)) {
                ctx.sendJson(409, Map.of(
                    "runId", runId,
                    "cancelled", false,
                    "state", run.state().name(),
                    "message", "回测已结束，无法取消"));
                return;
            }
            ctx.sendJson(202, Map.of(
                "runId", runId,
                "cancelled", true,
                "state", run.state().name(),
                "message", "取消信号已提交；回测会在下一个交易日边界停下"));
        }
    }

    /**
     * GET /api/backtest/progress?runId=xxx — 查看回测进度。
     *
     * <p>进度来自 {@code BacktestJobService} 的 runId 注册表（每日回调时更新），
     * 返回 {running, strategyId, currentDay, totalDays, date}；未知 runId 也给全字段。
     */
    public static final class BacktestProgress implements RouteHandler {
        private final com.jujin.agent.quant.backtest.BacktestJobService jobs;
        public BacktestProgress(@Inject com.jujin.agent.quant.backtest.BacktestJobService jobs) {
            this.jobs = jobs;
        }
        @Override public void handle(HttpExchange ctx) throws Exception {
            String runId = queryParam(ctx, "runId", "");
            var r = jobs.status(runId);
            var m = new java.util.LinkedHashMap<String, Object>();
            if (r == null) {
                // 未知 runId 也要给出**完整字段**，否则轮询方会因缺键崩溃
                m.put("running", false);
                m.put("strategyId", "");
                m.put("currentDay", 0);
                m.put("totalDays", 0);
                m.put("date", "");
                m.put("error", "未知 runId：" + runId + "（句柄在内存里，重启后失效）");
            } else {
                m.put("running", r.state() == com.jujin.agent.quant.backtest.BacktestJobService.State.RUNNING);
                m.put("state", r.state().name());
                m.put("strategyId", r.strategyId());
                m.put("currentDay", r.currentDay());
                m.put("totalDays", r.totalDays());
                m.put("date", r.lastDate());
                if (r.state() == com.jujin.agent.quant.backtest.BacktestJobService.State.FAILED
                        || r.state() == com.jujin.agent.quant.backtest.BacktestJobService.State.CANCELLED) {
                    m.put("error", r.summary());
                }
            }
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
        @Override public void handle(HttpExchange ctx) throws Exception {
            int limit = com.jujin.agent.web.support.ApiSupport.intParam(ctx, "limit", 20);
            var logFile = StoragePaths.home().resolve(StoragePaths.OUTPUTS_BACKTEST).resolve("log.jsonl");
            if (!java.nio.file.Files.exists(logFile)) {
                ctx.sendJson(200, Map.of("results", List.of()));
                return;
            }
            // 反向 seek 只读末尾部分，每条日志约 200 字节，64KB 可覆盖约 300 条
            var results = readTailLines(logFile, limit);
            ctx.sendJson(200, Map.of("results", results));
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
        @Override public void handle(HttpExchange ctx) throws Exception {
            String runId = com.jujin.agent.web.support.ApiSupport.pathVar(ctx, "runId");
            var dir = StoragePaths.home().resolve(StoragePaths.OUTPUTS_BACKTEST);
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
        }
    }

    /** GET /api/backtest/latest — 读取最近回测结果（按策略分文件，取 mtime 最新）。 */
    public static final class BacktestLatest implements RouteHandler {
        public BacktestLatest() {}
        @Override public void handle(HttpExchange ctx) throws Exception {
            // 与 serializer 写入路径同源（StoragePaths.home()），自定义存储根下不再 404
            var dir = StoragePaths.home().resolve(StoragePaths.OUTPUTS_BACKTEST);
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
        }
    }
}
