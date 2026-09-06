package com.jujin.agent.app;

import com.jujin.agent.data.AgentEvent;
import com.jujin.agent.web.ApiException;
import com.jujin.agent.web.event.SseBroadcaster;
import com.jujin.agent.data.WebhookClient;
import com.jujin.agent.profile.ProfileGuidanceAgent;
import com.jujin.freeway.db.DatabaseBuilder;
import com.jujin.freeway.db.NamedDatabase;
import com.jujin.freeway.db.PoolConfig;
import com.jujin.freeway.http.filter.ErrorHandler;
import com.jujin.freeway.http.filter.ErrorHandlers;
import com.jujin.freeway.http.staticfile.StaticResourceMount;
import com.jujin.freeway.ioc.*;
import com.jujin.freeway.ioc.annotation.Inject;
import com.jujin.freeway.ioc.symbol.SymbolSpec;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.nio.file.Path;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Application facade module — cross-cutting concerns visible at the top level:
 * SSE event bridge, static file serving, global health checks, config initialization.
 */
public final class AppModule implements ModuleEx {

    private static final Logger LOG = LoggerFactory.getLogger(AppModule.class);

    /**
     * 类型化配置声明 — 解析经 {@link SymbolSpec}（非法值报错带键名上下文），
     * 取值仍走 {@link ConfigBootstrap} 级联（bind 门控期容器未就绪）。
     */
    private static final SymbolSpec<Integer> POOL_MAX_SIZE =
        SymbolSpec.of("freeway.db.pool.max-size", Integer.class, 20, Integer::parseInt, "主库连接池上限");
    private static final SymbolSpec<Integer> POOL_MIN_IDLE =
        SymbolSpec.of("freeway.db.pool.min-idle", Integer.class, 2, Integer::parseInt, "主库连接池保底空闲");
    private static final SymbolSpec<Duration> POOL_CONN_TIMEOUT =
        SymbolSpec.of("freeway.db.pool.connection-timeout", Duration.class,
            Duration.ofSeconds(30), AppModule::parseDuration, "连接池借出等待（30s/PT30S/2m）");
    private static final SymbolSpec<Integer> COMPACT_THRESHOLD_MB =
        SymbolSpec.of("agent.db.compact-threshold-mb", Integer.class, 4096, Integer::parseInt,
            "H2 空洞回收阈值（MB）");

    @Override
    public void bind(Binder binder) {
        // ── H2 两库（方案 A，2026-08）——按"可再生快照"语义隔离 ─
        // 业务库（主库）: store/fundamentals.mv.db → fin_data + precomputed_factors
        //   + tech_indicators + stock_daily_meta + market_context（三库合并后预计算并入）
        //   DbModule 自动创建，freeway.db.url 见 AgentConfigLoader 内嵌默认值
        // 回测快照库: store/market.mv.db → daily_chunk + market_context
        //   （可独立归档/重建：删除文件重启即从 KlineStore 重建，不影响业务库）
        // URL 参数（AUTO_SERVER/DB_CLOSE_DELAY/MODE/TRACE_LEVEL_FILE/LOCK_TIMEOUT/
        //   WRITE_DELAY/CACHE_SIZE）见 AgentConfigLoader/各 Store 的 jdbcUrl()。
        // 连接池参数与主库共用 freeway.db.pool.* 配置键（AgentConfigLoader 提供默认值，
        // 用户可在 config.json 覆盖）——两库统一受控。
        int poolMaxSize = intConfig(POOL_MAX_SIZE);
        int poolMinIdle = intConfig(POOL_MIN_IDLE);
        var connTimeout = durationConfig(POOL_CONN_TIMEOUT);

        var marketDb = DatabaseBuilder.from(
            pool(
                com.jujin.agent.data.db.MarketDailyStore.jdbcUrl(
                    com.jujin.agent.data.StoragePaths.ROOT),
                poolMaxSize, poolMinIdle, connTimeout))
            .build();
        binder.contribute(NamedDatabase.class)
            .add(new NamedDatabase(com.jujin.agent.data.db.MarketDailyStore.DB_NAME, marketDb));

        // ── H2 库空洞回收: 启动早期(连接池建连前)对超过阈值的库执行 SHUTDOWN COMPACT ──
        // MVStore 覆盖写不收缩文件,因子全市场重算可把库膨胀到 10 倍以上(实测 27G→2.3G);
        // 阈值可配 agent.db.compact-threshold-mb(默认 4096)。注册在 AppModule 首位,
        // 确保先于 freeway.db.migration 执行 — 此时无活跃连接, compact 无冲突。
        binder.contribute(RuntimeHook.class).add("app.db.compact",
            new DbCompactHook(intConfig(COMPACT_THRESHOLD_MB) * 1048576L));

        // ── User profile ─────────────────────────────────────
        binder.bind(com.jujin.agent.profile.UserProfileStore.class).to(com.jujin.agent.profile.UserProfileStore.class);
        binder.bind(com.jujin.agent.profile.ProfileGuidanceAgent.class).to(com.jujin.agent.profile.ProfileGuidanceAgent.class);
        binder.bind(com.jujin.agent.profile.StyleMatcher.class).to(com.jujin.agent.profile.StyleMatcher.class);
        binder.bind(com.jujin.agent.profile.StyleBasedStockPicker.class)
            .to(com.jujin.agent.profile.StyleBasedStockPicker.class);


        // ── Chat Agent v2 — 恒注册（blank-key 客户端可安全构造；HTTP 层由
        //    LlmGateFilter 统一 503，不再按 LLM 就绪分叉绑定）───────────
        binder.bind(com.jujin.agent.chat.IntentClassifier.class).to(com.jujin.agent.chat.IntentClassifier.class);
        binder.bind(com.jujin.agent.chat.ChatMemory.class).to(com.jujin.agent.chat.ChatMemory.class);
        binder.bind(com.jujin.agent.chat.ChatAgent.class)
            .to(com.jujin.agent.chat.ChatAgent.class);

        // ── Metrics collector (consumed by web/handler/MetricsHandler) ──
        binder.bind(MetricsCollector.class).to(MetricsCollector.class);

        // ── WebHook 有界发送器（两处事件钩子共用，见 WebhookNotifier）──
        binder.bind(WebhookNotifier.class).to(WebhookNotifier.class);

        // Subscribe EventBus → broadcast (SSE + WebHook)
        binder.contribute(RuntimeHook.class).add(
            "app.events",
            new RuntimeHook() {
                @Override
                public void start(Container c) {
                    var bus = c.get(EventBus.class);
                    var sse = c.get(SseBroadcaster.class);
                    // EventBus 按具体类精确匹配 — 接口订阅永不触发（历史缺陷）。
                    // 必须对每个 record 类型分别订阅。
                    var handler = (java.util.function.Consumer<AgentEvent>) event -> {
                        sse.broadcast(event.toSse());
                        // WebHook notification for diagnosis done / collect done / alerts
                        String msg = toNotify(event);
                        if (msg != null) {
                            c.get(WebhookNotifier.class).notify(msg);
                        }
                    };
                    subscribeAgent(bus, handler, AgentEvent.DataCollectStarted.class);
                    subscribeAgent(bus, handler, AgentEvent.DataCollectProgress.class);
                    subscribeAgent(bus, handler, AgentEvent.DataCollectDone.class);
                    subscribeAgent(bus, handler, AgentEvent.DataCollectFailed.class);
                    subscribeAgent(bus, handler, AgentEvent.DiagnosisStarted.class);
                    subscribeAgent(bus, handler, AgentEvent.DiagnosisDone.class);
                    subscribeAgent(bus, handler, AgentEvent.DiagnosisFailed.class);
                    subscribeAgent(bus, handler, AgentEvent.FreshnessAlert.class);
                    subscribeAgent(bus, handler, AgentEvent.PriceAlert.class);
                }

                private void subscribeAgent(EventBus bus, java.util.function.Consumer<AgentEvent> handler,
                                            Class<? extends AgentEvent> type) {
                    bus.subscribe(type, handler::accept);
                }

                private String toNotify(AgentEvent event) {
                    return switch (event) {
                        case AgentEvent.DiagnosisDone d -> "诊股完成: " +
                            d.code() +
                            " " +
                            d.decision() +
                            " (" +
                            d.confidence() +
                            "%)";
                        case AgentEvent.DiagnosisFailed f -> "诊股失败: " +
                            f.code() +
                            " — " +
                            f.error();
                        case AgentEvent.DataCollectDone d -> "数据采集: " +
                            d.collected() +
                            " 条";
                        case AgentEvent.DataCollectFailed f -> "采集失败: " +
                            f.error();
                        case AgentEvent.FreshnessAlert a -> "数据新鲜度: " +
                            a.code() +
                            " 最新K线: " +
                            a.latestDate();
                        case AgentEvent.PriceAlert a -> "价格预警: " +
                            a.name() +
                            "(" + a.code() + ") " +
                            a.direction() + " " +
                            a.targetPrice().toString();
                        default -> null;
                    };
                }
            }
        ).before("data.warmup");

        // ── 回测 / 评分域事件 → SSE + WebHook（EventBus 事件化） ──
        binder.contribute(RuntimeHook.class).add(
            "backtest.events",
            new RuntimeHook() {
                private com.jujin.agent.analysis.event.ProgressEventsPublisher publisher;

                @Override
                public void start(Container c) {
                    var bus = c.get(EventBus.class);
                    var sse = c.get(SseBroadcaster.class);
                    // 预计算/批量评分进度 → 事件（2s 采样节流, 零侵入 quant 模块）
                    publisher = new com.jujin.agent.analysis.event.ProgressEventsPublisher(
                        bus, c.get(com.jujin.agent.quant.BatchScoringService.class));
                    publisher.start();
                    bus.subscribe(com.jujin.agent.quant.backtest.BacktestEvents.Started.class,
                        e -> sse.broadcast(sseJson(e)));
                    bus.subscribe(com.jujin.agent.quant.backtest.BacktestEvents.Progress.class,
                        e -> sse.broadcast(sseJson(e)));
                    bus.subscribe(com.jujin.agent.quant.backtest.BacktestEvents.Completed.class,
                        e -> {
                            sse.broadcast(sseJson(e));
                            notify(c, "回测完成: " + e.strategyId() + " 收益 "
                                + Math.round(e.metrics().totalReturn() * 10000) / 100.0 + "%");
                        });
                    bus.subscribe(com.jujin.agent.quant.backtest.BacktestEvents.Failed.class,
                        e -> {
                            sse.broadcast(sseJson(e));
                            notify(c, "回测失败: " + e.runId() + " — " + e.error());
                        });
                    bus.subscribe(com.jujin.agent.quant.backtest.BacktestEvents.OrderExecuted.class,
                        e -> sse.broadcast(sseJson(e)));
                    bus.subscribe(com.jujin.agent.analysis.event.AnalysisEvents.BatchScoresReady.class,
                        e -> {
                            sse.broadcast(sseJson(e));
                            notify(c, "批量评分完成: " + e.totalScored() + " 只");
                        });
                    bus.subscribe(com.jujin.agent.analysis.event.AnalysisEvents.PrecomputeCompleted.class,
                        e -> {
                            sse.broadcast(sseJson(e));
                            notify(c, "预计算完成(" + e.kind() + "): " + e.from() + " ~ " + e.to());
                        });
                    bus.subscribe(com.jujin.agent.analysis.event.AnalysisEvents.PrecomputeFailed.class,
                        e -> {
                            sse.broadcast(sseJson(e));
                            notify(c, "预计算失败(" + e.kind() + "): " + e.error());
                        });
                    bus.subscribe(com.jujin.agent.analysis.event.AnalysisEvents.PrecomputeProgress.class,
                        e -> sse.broadcast(sseJson(e)));
                    bus.subscribe(com.jujin.agent.analysis.event.AnalysisEvents.BatchStatusChanged.class,
                        e -> sse.broadcast(sseJson(e)));
                }

                @Override
                public void stop(Container c) {
                    if (publisher != null) publisher.close();  // 停采样线程（RuntimeHook.stop 经 shutdown hook 触发）
                    try { c.get(SseBroadcaster.class).close(); } catch (Exception ignored) {}  // 停 SSE 消费者线程
                }

                /** WebHook 异步发送 — 经有界单线程串行，不阻塞发布线程（回测 VT / 预计算 VT）。 */
                private void notify(Container c, String msg) {
                    c.get(WebhookNotifier.class).notify(msg);
                }

                private String sseJson(Object event) {
                    var m = new java.util.LinkedHashMap<String, Object>();
                    switch (event) {
                        case com.jujin.agent.quant.backtest.BacktestEvents.Started e -> {
                            m.put("type", "backtest.started");
                            m.put("runId", e.runId()); m.put("strategyId", e.strategyId());
                            m.put("totalDays", e.totalDays());
                            m.put("start", e.start().toString()); m.put("end", e.end().toString());
                        }
                        case com.jujin.agent.quant.backtest.BacktestEvents.Progress e -> {
                            m.put("type", "backtest.progress");
                            m.put("runId", e.runId()); m.put("strategyId", e.strategyId());
                            m.put("currentDay", e.currentDay()); m.put("totalDays", e.totalDays());
                            m.put("date", e.date().toString());
                        }
                        case com.jujin.agent.quant.backtest.BacktestEvents.Completed e -> {
                            m.put("type", "backtest.completed");
                            m.put("runId", e.runId()); m.put("strategyId", e.strategyId());
                            m.put("metrics", e.metrics().toJson());
                        }
                        case com.jujin.agent.quant.backtest.BacktestEvents.Failed e -> {
                            m.put("type", "backtest.failed");
                            m.put("runId", e.runId()); m.put("strategyId", e.strategyId());
                            m.put("error", e.error());
                        }
                        case com.jujin.agent.quant.backtest.BacktestEvents.OrderExecuted e -> {
                            m.put("type", "backtest.order");
                            m.put("runId", e.runId()); m.put("date", e.date().toString());
                            m.put("orders", e.orders().size()); m.put("nav", e.nav());
                        }
                        case com.jujin.agent.analysis.event.AnalysisEvents.BatchScoresReady e -> {
                            m.put("type", "batch.scores.ready");
                            m.put("date", e.date().toString());
                            m.put("totalScored", e.totalScored()); m.put("topCount", e.topCount());
                        }
                        case com.jujin.agent.analysis.event.AnalysisEvents.PrecomputeCompleted e -> {
                            m.put("type", "precompute.completed");
                            m.put("kind", e.kind());
                            m.put("from", e.from().toString()); m.put("to", e.to().toString());
                        }
                        case com.jujin.agent.analysis.event.AnalysisEvents.PrecomputeFailed e -> {
                            m.put("type", "precompute.failed");
                            m.put("kind", e.kind()); m.put("error", e.error());
                        }
                        case com.jujin.agent.analysis.event.AnalysisEvents.PrecomputeProgress e -> {
                            m.put("type", "precompute.progress");
                            m.put("kind", e.kind()); m.put("done", e.done()); m.put("total", e.total());
                        }
                        case com.jujin.agent.analysis.event.AnalysisEvents.BatchStatusChanged e -> {
                            m.put("type", "batch.status");
                            m.put("running", e.running());
                            m.put("status", e.status()); m.put("totalScored", e.totalScored());
                        }
                        default -> {}
                    }
                    return com.jujin.freeway.commons.json.JsonUtils.stringify(m);
                }
            }
        );

        // ── Unified error handling (freeway 1.3.8: ErrorHandler) ──
        // 框架默认 handler 优先(413/415/400), 其余异常统一 500 JSON。
        // 注意：响应只回固定文案，不泄漏内部异常消息（路径/DB/上游细节），详情进日志。
        binder.contribute(ErrorHandler.class)
            .add(ErrorHandlers.defaultHandler())
            .add((resp, ex) -> {
                if (ex instanceof ApiException ae) {
                    resp.sendJson(ae.status(), Map.of("error", ae.getMessage()));
                    return true;
                }
                return false;
            })
            .add((resp, ex) -> {
                LOG.error("Unhandled error in HTTP handler", ex);
                resp.sendJson(500, Map.of("error", "internal error"));
                return true;
            });

        // ── Static frontend (SPA fallthrough) ───────────────
        binder
            .contribute(StaticResourceMount.class)
            .add(
                StaticResourceMount.classpath("/", "/frontend").fallthrough(
                    true
                )
            );
    }

    /**
     * WebHook 有界发送器 — 单例，被 {@code app.events}/{@code backtest.events} 共用。
     *
     * <p>旧实现每条事件起一条虚线程调发送：采集进度风暴下瞬间数千短命线程。
     * 此处收敛到单虚线程串行发送 + 失败静默丢弃（通知本就 best-effort）。
     * 容器关闭时经 {@link AutoCloseable} 停 worker。
     */
    public static final class WebhookNotifier implements AutoCloseable {
        private final WebhookClient client;
        private final java.util.concurrent.ExecutorService exec;

        @Inject
        public WebhookNotifier(WebhookClient client) {
            this.client = client;
            this.exec = java.util.concurrent.Executors.newSingleThreadExecutor(
                Thread.ofVirtual().name("webhook-notify").factory());
        }

        /** 入队发送（永不抛；关闭期拒绝提交也静默丢弃）。 */
        public void notify(String msg) {
            try {
                exec.execute(() -> {
                    try { client.send(msg); } catch (Exception ignored) {}
                });
            } catch (Exception ignored) {
            }
        }

        @Override
        public void close() {
            exec.shutdown();
        }
    }

    /** 旁路库连接池 — 凭据/参数沿用 freeway.db.* 配置键（与主库统一受控）。 */
    private static PoolConfig pool(String url, int maxSize, int minIdle, Duration connectionTimeout) {
        String username = ConfigBootstrap.resolve("freeway.db.username");
        String password = ConfigBootstrap.resolve("freeway.db.password");
        return new PoolConfig(
            url,
            username != null && !username.isBlank() ? username : "sa",
            password != null ? password : "",
            maxSize, minIdle, connectionTimeout,
            PoolConfig.DEFAULT_MAX_LIFETIME, PoolConfig.DEFAULT_MAX_IDLE_TIME,
            PoolConfig.DEFAULT_CLEAN_INTERVAL, PoolConfig.DEFAULT_HEALTH_CHECK_QUERY,
            PoolConfig.DEFAULT_HEALTH_CHECK_TIMEOUT, PoolConfig.DEFAULT_QUERY_TIMEOUT);
    }

    /** 读整数配置（bind 门控期容器未就绪，走 ConfigBootstrap 级联；非法值记 warn 回默认）。 */
    private static int intConfig(SymbolSpec<Integer> spec) {
        try {
            return spec.parse(ConfigBootstrap.resolve(spec.key()));
        } catch (IllegalArgumentException e) {
            LOG.warn("非法配置，回默认值: {}", e.getMessage());
            return spec.defaultValue();
        }
    }

    /** 读时长配置（bind 门控期走 ConfigBootstrap 级联；非法值记 warn 回默认）。 */
    private static Duration durationConfig(SymbolSpec<Duration> spec) {
        try {
            return spec.parse(ConfigBootstrap.resolve(spec.key()));
        } catch (IllegalArgumentException e) {
            LOG.warn("非法配置，回默认值: {}", e.getMessage());
            return spec.defaultValue();
        }
    }

    /**
     * 时长解析 — 支持 {@code 30s}/{@code 30}（秒）、{@code 2m}/{@code 1h}/{@code 1d}、
     * ISO-8601（{@code PT30S}）。旧实现只认尾随 {@code s}。
     */
    static Duration parseDuration(String raw) {
        String s = raw.strip();
        try {
            return Duration.parse(s);  // ISO-8601
        } catch (Exception ignored) {
        }
        var m = java.util.regex.Pattern.compile("^(\\d+)\\s*([smhd]?)$").matcher(s);
        if (m.matches()) {
            long n = Long.parseLong(m.group(1));
            return switch (m.group(2)) {
                case "m" -> Duration.ofMinutes(n);
                case "h" -> Duration.ofHours(n);
                case "d" -> Duration.ofDays(n);
                default -> Duration.ofSeconds(n);
            };
        }
        throw new IllegalArgumentException("无法解析时长: '" + raw + "'");
    }
}
