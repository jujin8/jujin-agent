package com.jujin.agent.web.handler;

import static com.jujin.agent.web.ApiSupport.badRequest;

import com.jujin.agent.analyst.*;
import com.jujin.agent.analyst.analyst.*;
import com.jujin.agent.data.*;
import com.jujin.agent.scheduler.ScheduleManager;
import com.jujin.agent.web.ApiSupport;
import com.jujin.agent.web.event.SseBroadcaster;
import com.jujin.freeway.http.HttpContext;
import com.jujin.freeway.http.route.RouteHandler;
import com.jujin.freeway.http.sse.SseEmitter;
import com.jujin.freeway.ioc.annotation.Inject;

import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static com.jujin.agent.web.ApiSupport.intParam;
import static com.jujin.agent.web.ApiSupport.pathVar;
import static com.jujin.agent.web.ApiSupport.queryParam;

/**
 * System-level routes — status, DAG, diagnostics metadata, SSE event stream, scheduler.
 */
public final class SystemHandlers {

    private SystemHandlers() {}

    public static final class Latest implements RouteHandler {
        private final DiagnosisStoreV2 store;
        public Latest(@Inject DiagnosisStoreV2 store) { this.store = store; }
        @Override public void handle(HttpContext ctx) throws Exception {
            String date = queryParam(ctx, "date");
            LocalDate d = ApiSupport.dateParam(date, LocalDate.now(), "date");
            var results = store.queryRange(d.minusDays(1), d, 50);
            var summary = new LinkedHashMap<String, Object>();
            long buys = results.stream().filter(r ->
                "BUY".equals(r.get("decision")) || "OVERWEIGHT".equals(r.get("decision"))).count();
            long sells = results.stream().filter(r ->
                "SELL".equals(r.get("decision")) || "UNDERWEIGHT".equals(r.get("decision"))).count();
            summary.put("total", results.size()); summary.put("buys", buys);
            summary.put("holds", results.size() - buys - sells); summary.put("sells", sells);
            summary.put("results", results);
            ctx.sendJson(200, summary);
        }
    }

    public static final class Stats implements RouteHandler {
        private final DiagnosisMemory memory;
        public Stats(@Inject DiagnosisMemory memory) { this.memory = memory; }
        @Override public void handle(HttpContext ctx) throws Exception {
            var m = new LinkedHashMap<String, Object>();
            m.put("memoryEntries", memory.listEntries().size());
            m.put("markets", "CN,US,HK");
            ctx.sendJson(200, m);
        }
    }

    public static final class FullHealth implements RouteHandler {
        private final DiagnosisStoreV2 store;
        private final com.jujin.agent.data.db.NewsCache newsCache;
        public FullHealth(@Inject DiagnosisStoreV2 store,
                          @Inject com.jujin.agent.data.db.NewsCache newsCache) {
            this.store = store; this.newsCache = newsCache;
        }
        @Override public void handle(HttpContext ctx) throws Exception {
            var h = new LinkedHashMap<String, Object>();
            h.put("server", "running");
            try { store.query("600519", 1); h.put("kline_store", "ok"); }
            catch (Exception e) { h.put("kline_store", "unavailable"); }
            // 修复：旧实现每次健康检查真实抓取一次新闻（打东财、慢端点）；改为本地 NewsCache 探测
            try {
                newsCache.latestDate("600519").ifPresentOrElse(
                    d -> h.put("news_cn", "ok@" + d), () -> h.put("news_cn", "no-cache"));
            } catch (Exception e) { h.put("news_cn", "unavailable"); }
            ctx.sendJson(200, h);
        }
    }

    public static final class Dag implements RouteHandler {
        private final GraphSetup graphSetup;
        public Dag(@Inject GraphSetup graphSetup) { this.graphSetup = graphSetup; }
        @Override public void handle(HttpContext ctx) throws Exception {
            var g = graphSetup.getGraph();
            String puml = g.toPlantuml();
            ctx.setHeader("Content-Type", "text/plain;charset=utf-8");
            ctx.send(200, puml);
        }
    }

    public static final class DataFeedInfo implements RouteHandler {
        private final DataFeed dataFeed;
        public DataFeedInfo(@Inject DataFeed dataFeed) { this.dataFeed = dataFeed; }
        @Override public void handle(HttpContext ctx) throws Exception {
            if ("adapters".equals(queryParam(ctx, "detail"))) {
                ctx.sendJson(200, dataFeed.adapterHealth());
                return;
            }
            var health = dataFeed.healthCheck();
            var info = new LinkedHashMap<String, Object>();
            info.put("markets", List.of("CN","US","HK"));
            info.put("adapterCount", health.size());
            info.put("topics", health);
            ctx.sendJson(200, info);
        }
    }

    /** Health check — GET /api/analysis/health */
    public static final class Health implements RouteHandler {
        private final com.jujin.agent.analyst.LlmClient fast;
        public Health(@Inject("fast") com.jujin.agent.analyst.LlmClient fast) {
            this.fast = fast;
        }
        @Override public void handle(HttpContext ctx) throws Exception {
            boolean ready = fast != null;
            ctx.sendJson(200, Map.of(
                "analysis", ready ? "ready" : "disabled",
                "llm", ready ? "configured" : "missing",
                "markets", "CN,US,HK"));
        }
    }

    /** Stock search — GET /api/search?q=xxx */
    public static final class Search implements RouteHandler {
        private final StockInfoIndex idx;
        public Search(@Inject StockInfoIndex idx) { this.idx = idx; }
        @Override public void handle(HttpContext ctx) throws Exception {
            String q = queryParam(ctx, "q");
            if (q == null || q.isBlank()) {
                throw badRequest("缺少 q 参数");
            }
            // 修复：limit 非数字时容错回默认（旧实现 parseInt 抛 NFE → 500）
            int limit = Math.min(20, intParam(ctx, "limit", 10));
            var results = idx.search(q, limit).stream()
                .map(id -> {
                    var core = idx.getCore(id);
                    var m = new LinkedHashMap<String, Object>();
                    m.put("code", id.code());
                    m.put("name", id.name());
                    m.put("market", id.market().name());
                    if (core != null) {
                        m.put("exchange", core.exchange().name());
                        m.put("board", core.board().name());
                        m.put("area", core.area());
                    }
                    return m;
                })
                .toList();
            ctx.sendJson(200, Map.of("query", q, "count", results.size(), "results", results));
        }
    }

    /** SSE event stream — GET /api/events/stream（原 AppModule 内联 lambda 类化）。 */
    public static final class SseStream implements RouteHandler {
        private final SseBroadcaster sse;
        public SseStream(@Inject SseBroadcaster sse) { this.sse = sse; }
        @Override public void handle(HttpContext ctx) throws Exception {
            SseEmitter emitter = null;
            try {
                emitter = ctx.sse();
                sse.register(emitter);
                sse.broadcast("{\"type\":\"connected\"}");
                // 存活探测由框架 emitter 内置 15s `: ping` 心跳承担（应用层不可再
                // send 探活 — SseEvent 会包成 data: 行发给客户端造成脏事件，且
                // closed 状态框架未公开）。静默断线时消费者线程在下次广播写失败
                // 后退出并清理；哨兵 + clear-then-offer 保证注销不丢（见 SseBroadcaster）。
                while (!Thread.currentThread().isInterrupted() && sse.isRegistered(emitter)) {
                    Thread.sleep(5000);
                }
            } catch (Exception ignored) {
                // Client disconnected or server shutting down
            } finally {
                if (emitter != null) sse.unregister(emitter);
            }
        }
    }

    /** Scheduler status — GET /api/scheduler。 */
    public static final class SchedulerStatus implements RouteHandler {
        private final ScheduleManager scheduler;
        public SchedulerStatus(@Inject ScheduleManager scheduler) { this.scheduler = scheduler; }
        @Override public void handle(HttpContext ctx) throws Exception {
            var m = new LinkedHashMap<String, Object>();
            m.put("running", scheduler.isRunning());
            m.put("tasks", scheduler.status());
            ctx.sendJson(200, m);
        }
    }

    /** Scheduler manual trigger — POST /api/scheduler/{id}/run。 */
    public static final class SchedulerRun implements RouteHandler {
        private final ScheduleManager scheduler;
        public SchedulerRun(@Inject ScheduleManager scheduler) { this.scheduler = scheduler; }
        @Override public void handle(HttpContext ctx) throws Exception {
            String id = pathVar(ctx, "id");
            var result = scheduler.runNow(id);
            ctx.sendJson(result.containsKey("error") && !result.containsKey("status") ? 400 : 200, result);
        }
    }

    /** 策略插件自检 — GET /api/strategy/health?mode=quick|full（默认 quick，5 分钟缓存）。 */
    public static final class StrategyHealth implements RouteHandler {
        private final com.jujin.agent.analysis.StrategyHealthService health;
        public StrategyHealth(@Inject com.jujin.agent.analysis.StrategyHealthService health) {
            this.health = health;
        }
        @Override public void handle(HttpContext ctx) throws Exception {
            boolean full = "full".equals(queryParam(ctx, "mode"));
            var results = full ? health.fullChecks() : health.quickChecks();
            var out = new LinkedHashMap<String, Object>();
            out.put("mode", full ? "full" : "quick");
            out.put("disabled", health.disabledIds());
            var strategies = new LinkedHashMap<String, Object>();
            for (var e : results.entrySet()) {
                var r = e.getValue();
                var m = new LinkedHashMap<String, Object>();
                m.put("ok", r.ok());
                m.put("status", r.ok() ? (r.warnings().isEmpty() ? "ok" : "warning") : "disabled");
                m.put("warnings", r.warnings());
                m.put("errors", r.errors());
                strategies.put(e.getKey(), m);
            }
            out.put("strategies", strategies);
            ctx.sendJson(200, out);
        }
    }
}
