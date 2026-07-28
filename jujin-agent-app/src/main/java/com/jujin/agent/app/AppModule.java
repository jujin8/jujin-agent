package com.jujin.agent.app;

import com.jujin.agent.data.AgentEvent;
import com.jujin.agent.data.StoragePaths;
import com.jujin.agent.data.WebhookClient;
import com.jujin.agent.profile.ProfileGuidanceAgent;
import com.jujin.agent.profile.ProfileHandlers;
import com.jujin.freeway.db.DatabaseBuilder;
import com.jujin.freeway.db.DatabaseHub;
import com.jujin.freeway.db.DatabaseNamed;
import com.jujin.freeway.db.PoolConfig;
import com.jujin.freeway.http.filter.ExceptionMapper;
import com.jujin.agent.app.ConfigBootstrap;
import com.jujin.freeway.http.route.Route;
import com.jujin.freeway.http.sse.SseEmitter;
import com.jujin.freeway.http.staticfile.StaticResourceMount;
import com.jujin.freeway.ioc.*;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Application facade module — cross-cutting concerns visible at the top level:
 * SSE event bridge, static file serving, global health checks, config initialization.
 */
public final class AppModule implements ModuleEx {

    private static final List<SseEmitter> CONNECTED =
        new CopyOnWriteArrayList<>();

    @Override
    public void bind(Binder binder) {
        // ── H2 数据库拆分 — 两层数据各自独立，互不影响 ─
        // 主库: store/fundamentals.mv.db → fin_data (L1 基础数据，DbModule 自动创建)
        // 预计算库: store/precomputed.mv.db → precomputed_factors/market_context/
        //   stock_daily_meta/tech_indicators (L2 预处理，从 L1 可重建)
        // 回测产出走 outputs/backtest/ JSON 文件，不占 H2
        String appDir = System.getProperty("user.home") + "/.jujin-agent/store";
        var precomputedDb = DatabaseBuilder.from(
            PoolConfig.defaults(
                "jdbc:h2:file:" + appDir + "/precomputed;AUTO_SERVER=TRUE;MODE=MySQL;TRACE_LEVEL_FILE=0",
                "sa", ""))
            .build();
        binder.contribute(DatabaseNamed.class)
            .add(new DatabaseNamed("precomputed", precomputedDb));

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
        binder.contribute(Route.class).add(
            Route.get("/api/events/stream", ctx -> {
                SseEmitter emitter = null;
                try {
                    emitter = ctx.sse();
                    CONNECTED.add(emitter);
                    emitter.send("{\"type\":\"connected\"}");
                    while (!Thread.currentThread().isInterrupted()) {
                        Thread.sleep(15000);
                        emitter.send("{\"type\":\"heartbeat\"}");
                    }
                } catch (Exception ignored) {
                    // Client disconnected or server shutting down
                } finally {
                    if (emitter != null) CONNECTED.remove(emitter);
                }
            })
        );

        // Subscribe EventBus → broadcast (SSE + WebHook)
        binder.contribute(RuntimeHook.class).add(
            "app.events",
            new RuntimeHook() {
                @Override
                public void start(Container c) {
                    c.get(EventBus.class).subscribe(AgentEvent.class, event -> {
                        String sse = event.toSse();
                        for (var emitter : CONNECTED) {
                            try {
                                emitter.send(sse);
                            } catch (Exception ignored) {
                                CONNECTED.remove(emitter);
                            }
                        }
                        // WebHook notification for diagnosis done / collect done / alerts
                        String msg = toNotify(event);
                        if (msg != null) c.get(WebhookClient.class).send(msg);
                    });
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

        // ── Unified error handling ──────────────────────────
        binder.contribute(ExceptionMapper.class).add((ctx, ex) -> {
            var msg = Map.of("error",
                ex.getMessage() != null ? ex.getMessage() : "internal error");
            ctx.sendJson(500, msg);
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
