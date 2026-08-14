package com.jujin.agent.app;

import com.jujin.agent.data.AgentEvent;
import com.jujin.agent.data.WebhookClient;
import com.jujin.agent.profile.ProfileGuidanceAgent;
import com.jujin.agent.profile.ProfileHandlers;
import com.jujin.freeway.db.DatabaseBuilder;
import com.jujin.freeway.db.NamedDatabase;
import com.jujin.freeway.db.PoolConfig;
import com.jujin.freeway.http.filter.ErrorHandler;
import com.jujin.freeway.http.filter.ErrorHandlers;
import com.jujin.agent.app.ConfigBootstrap;
import com.jujin.freeway.http.route.Route;
import com.jujin.freeway.http.sse.SseEmitter;
import com.jujin.freeway.http.staticfile.StaticResourceMount;
import com.jujin.freeway.ioc.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Application facade module — cross-cutting concerns visible at the top level:
 * SSE event bridge, static file serving, global health checks, config initialization.
 */
public final class AppModule implements ModuleEx {

    private static final Logger LOG = LoggerFactory.getLogger(AppModule.class);

    /** SSE 广播器 — 每客户端串行队列 + 虚拟线程消费者（同步发送不阻塞发布线程）。 */
    static final SseBroadcaster SSE = new SseBroadcaster();

    @Override
    public void bind(Binder binder) {
        // ── H2 数据库拆分 — 按访问模式物理隔离，每库独立连接池/页面缓存 ─
        // 主库: store/fundamentals.mv.db → fin_data (L1 基础数据，DbModule 自动创建)
        // 预计算库: store/precomputed.mv.db → precomputed_factors/tech_indicators
        //   （+ 遗留 stock_daily_meta/market_context，仅回退读取，不再写入）
        // 市场快照库: store/market.mv.db → daily_chunk/market_context
        //   （回测热数据，按交易日打包 BLOB，独立 compact，避免与因子库互相污染）
        String appDir = System.getProperty("user.home") + "/.jujin-agent/store";
        // 与 PrecomputedFactorStore.dbUrl 同源派生（appDir/store/precomputed），避免双处硬编码漂移
        var precomputedDb = DatabaseBuilder.from(
            PoolConfig.defaults(
                com.jujin.agent.data.db.PrecomputedFactorStore.jdbcUrl(
                    java.nio.file.Path.of(System.getProperty("user.home"), ".jujin-agent")),
                "sa", ""))
            .build();
        binder.contribute(NamedDatabase.class)
            .add(new NamedDatabase("precomputed", precomputedDb));

        var marketDb = DatabaseBuilder.from(
            PoolConfig.defaults(
                com.jujin.agent.data.db.MarketDailyStore.jdbcUrl(
                    Path.of(System.getProperty("user.home"), ".jujin-agent")),
                "sa", ""))
            .build();
        binder.contribute(NamedDatabase.class)
            .add(new NamedDatabase(com.jujin.agent.data.db.MarketDailyStore.DB_NAME, marketDb));

        // ── User profile ─────────────────────────────────────
        binder.bind(com.jujin.agent.profile.UserProfileStore.class).to(com.jujin.agent.profile.UserProfileStore.class);
        binder.bind(com.jujin.agent.profile.ProfileGuidanceAgent.class).to(com.jujin.agent.profile.ProfileGuidanceAgent.class);
        binder.bind(com.jujin.agent.profile.StyleMatcher.class).to(com.jujin.agent.profile.StyleMatcher.class);
        binder.bind(com.jujin.agent.profile.StyleBasedStockPicker.class)
            .to(com.jujin.agent.profile.StyleBasedStockPicker.class);


        // ── Chat Agent v2 (conditional on LLM availability) ────
        boolean llmReady = ConfigBootstrap.resolveApiKey() != null;

        if (llmReady) {
            binder.bind(com.jujin.agent.chat.IntentClassifier.class).to(com.jujin.agent.chat.IntentClassifier.class);
            binder.bind(com.jujin.agent.chat.ChatMemory.class).to(com.jujin.agent.chat.ChatMemory.class);
            binder.bind(com.jujin.agent.chat.ChatAgent.class)
                .to(com.jujin.agent.chat.ChatAgent.class);
        }

        var routes = binder.contribute(Route.class);
        routes.add(Route.get("/api/profile", ProfileHandlers.GetProfile.class));
        routes.add(Route.put("/api/profile", ProfileHandlers.PutProfile.class));

        // ── Profile guidance endpoints ───────────────────────────
        routes.add(Route.post("/api/profile/guidance/start", ProfileHandlers.StartGuidance.class));
        routes.add(Route.post("/api/profile/guidance/answer", ProfileHandlers.AnswerGuidance.class));
        routes.add(Route.post("/api/profile/guidance/confirm", ProfileHandlers.ConfirmProfile.class));

        // ── Chat endpoints (503 when LLM not configured) ─────────
        var chatHelp = Map.of("error", "LLM not configured",
            "help", "Set env: LLM_API_KEY, LLM_BASE_URL, LLM_FAST_MODEL, LLM_DEEP_MODEL");
        if (llmReady) {
            routes.add(Route.post("/api/chat", com.jujin.agent.chat.handler.ChatHandlers.SendMessage.class));
            routes.add(Route.get("/api/chat/history", com.jujin.agent.chat.handler.ChatHandlers.GetHistory.class));
            routes.add(Route.delete("/api/chat/session", com.jujin.agent.chat.handler.ChatHandlers.ClearSession.class));
        } else {
            routes.add(Route.post("/api/chat", ctx -> ctx.sendJson(503, chatHelp)));
            routes.add(Route.get("/api/chat/history", ctx -> ctx.sendJson(503, chatHelp)));
            routes.add(Route.delete("/api/chat/session", ctx -> ctx.sendJson(503, chatHelp)));
        }

        // ── Metrics ───────────────────────────────────────────────
        binder.bind(MetricsCollector.class).to(MetricsCollector.class);
        routes.add(Route.get("/api/metrics", MetricsHandler.class));

        // ── SSE event stream ────────────────────────────────
        // 广播统一走 SseBroadcaster（每客户端串行队列 + 虚拟线程），
        // 慢客户端不再阻塞发布线程（回测执行线程/诊断线程）。
        // 心跳由框架 SseEmitter 自带（15s `: ping`）+ 单一心跳任务承担；
        // 连接线程只做轻量自检等待（历史缺陷：N 连接 × 各自 15s 广播心跳 = O(N²) 放大）。
        binder.contribute(Route.class).add(
            Route.get("/api/events/stream", ctx -> {
                SseEmitter emitter = null;
                try {
                    emitter = ctx.sse();
                    SSE.register(emitter);
                    SSE.broadcast("{\"type\":\"connected\"}");
                    while (!Thread.currentThread().isInterrupted() && SSE.isRegistered(emitter)) {
                        Thread.sleep(5000);
                    }
                } catch (Exception ignored) {
                    // Client disconnected or server shutting down
                } finally {
                    if (emitter != null) SSE.unregister(emitter);
                }
            })
        );

        // Subscribe EventBus → broadcast (SSE + WebHook)
        binder.contribute(RuntimeHook.class).add(
            "app.events",
            new RuntimeHook() {
                @Override
                public void start(Container c) {
                    var bus = c.get(EventBus.class);
                    // EventBus 按具体类精确匹配 — 接口订阅永不触发（历史缺陷）。
                    // 必须对每个 record 类型分别订阅。
                    var handler = (java.util.function.Consumer<AgentEvent>) event -> {
                        SSE.broadcast(event.toSse());
                        // WebHook notification for diagnosis done / collect done / alerts
                        String msg = toNotify(event);
                        if (msg != null) {
                            try {
                                var client = c.get(WebhookClient.class);
                                Thread.ofVirtual().start(() -> {
                                    try { client.send(msg); } catch (Exception ignored) {}
                                });
                            } catch (Exception ignored) {}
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
                    // 预计算/批量评分进度 → 事件（2s 采样节流, 零侵入 strategy 模块）
                    publisher = new com.jujin.agent.analysis.event.ProgressEventsPublisher(
                        bus, c.get(com.jujin.agent.strategy.BatchDiagnosisService.class));
                    publisher.start();
                    bus.subscribe(com.jujin.agent.backtest.BacktestEvents.Started.class,
                        e -> SSE.broadcast(sseJson(e)));
                    bus.subscribe(com.jujin.agent.backtest.BacktestEvents.Progress.class,
                        e -> SSE.broadcast(sseJson(e)));
                    bus.subscribe(com.jujin.agent.backtest.BacktestEvents.Completed.class,
                        e -> {
                            SSE.broadcast(sseJson(e));
                            notify(c, "回测完成: " + e.strategyId() + " 收益 "
                                + Math.round(e.metrics().totalReturn() * 10000) / 100.0 + "%");
                        });
                    bus.subscribe(com.jujin.agent.backtest.BacktestEvents.Failed.class,
                        e -> {
                            SSE.broadcast(sseJson(e));
                            notify(c, "回测失败: " + e.runId() + " — " + e.error());
                        });
                    bus.subscribe(com.jujin.agent.backtest.BacktestEvents.OrderExecuted.class,
                        e -> SSE.broadcast(sseJson(e)));
                    bus.subscribe(com.jujin.agent.analysis.event.AnalysisEvents.BatchScoresReady.class,
                        e -> {
                            SSE.broadcast(sseJson(e));
                            notify(c, "批量评分完成: " + e.totalScored() + " 只");
                        });
                    bus.subscribe(com.jujin.agent.analysis.event.AnalysisEvents.PrecomputeCompleted.class,
                        e -> {
                            SSE.broadcast(sseJson(e));
                            notify(c, "预计算完成(" + e.kind() + "): " + e.from() + " ~ " + e.to());
                        });
                    bus.subscribe(com.jujin.agent.analysis.event.AnalysisEvents.PrecomputeFailed.class,
                        e -> {
                            SSE.broadcast(sseJson(e));
                            notify(c, "预计算失败(" + e.kind() + "): " + e.error());
                        });
                    bus.subscribe(com.jujin.agent.analysis.event.AnalysisEvents.PrecomputeProgress.class,
                        e -> SSE.broadcast(sseJson(e)));
                    bus.subscribe(com.jujin.agent.analysis.event.AnalysisEvents.BatchStatusChanged.class,
                        e -> SSE.broadcast(sseJson(e)));
                }

                @Override
                public void stop(Container c) {
                    if (publisher != null) publisher.close();  // 停采样线程（RuntimeHook.stop 经 shutdown hook 触发）
                    SSE.close();  // 停 SSE 消费者线程
                }

                /** WebHook 异步发送 — 不阻塞发布线程（回测 VT / 预计算 VT）。 */
                private void notify(Container c, String msg) {
                    try {
                        var client = c.get(WebhookClient.class);
                        Thread.ofVirtual().start(() -> {
                            try { client.send(msg); } catch (Exception ignored) {}
                        });
                    } catch (Exception ignored) {}
                }

                private String sseJson(Object event) {
                    var m = new java.util.LinkedHashMap<String, Object>();
                    switch (event) {
                        case com.jujin.agent.backtest.BacktestEvents.Started e -> {
                            m.put("type", "backtest.started");
                            m.put("runId", e.runId()); m.put("strategyId", e.strategyId());
                            m.put("totalDays", e.totalDays());
                            m.put("start", e.start().toString()); m.put("end", e.end().toString());
                        }
                        case com.jujin.agent.backtest.BacktestEvents.Progress e -> {
                            m.put("type", "backtest.progress");
                            m.put("runId", e.runId()); m.put("strategyId", e.strategyId());
                            m.put("currentDay", e.currentDay()); m.put("totalDays", e.totalDays());
                            m.put("date", e.date().toString());
                        }
                        case com.jujin.agent.backtest.BacktestEvents.Completed e -> {
                            m.put("type", "backtest.completed");
                            m.put("runId", e.runId()); m.put("strategyId", e.strategyId());
                            m.put("metrics", e.metrics().toJson());
                        }
                        case com.jujin.agent.backtest.BacktestEvents.Failed e -> {
                            m.put("type", "backtest.failed");
                            m.put("runId", e.runId()); m.put("strategyId", e.strategyId());
                            m.put("error", e.error());
                        }
                        case com.jujin.agent.backtest.BacktestEvents.OrderExecuted e -> {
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
}
