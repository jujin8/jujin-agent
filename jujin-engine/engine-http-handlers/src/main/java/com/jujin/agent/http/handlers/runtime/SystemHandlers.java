package com.jujin.agent.http.handlers.runtime;

import com.jujin.agent.assess.assembly.PipelineAssembly;

import com.jujin.agent.llm.LlmClient;

import com.jujin.agent.assess.store.DiagnosisMemory;
import com.jujin.agent.assess.store.DiagnosisMemories;

import com.jujin.agent.assess.store.DiagnosisStorePort;

import static com.jujin.agent.http.support.ApiSupport.badRequest;

import com.jujin.agent.assess.analyst.*;
import com.jujin.agent.storage.*;
import com.jujin.agent.scheduler.ScheduleManager;
import com.jujin.agent.http.support.ApiSupport;
import com.jujin.agent.http.support.SseBroadcaster;
import com.jujin.freeway.http.HttpExchange;
import com.jujin.freeway.http.route.RouteHandler;
import com.jujin.freeway.http.sse.SseEmitter;
import com.jujin.freeway.ioc.annotation.Inject;

import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import com.jujin.agent.storage.model.DataTopic;

import static com.jujin.agent.http.support.ApiSupport.intParam;
import static com.jujin.agent.http.support.ApiSupport.pathVar;
import static com.jujin.agent.http.support.ApiSupport.queryParam;
import com.jujin.agent.market.source.MarketDataFeed;
import com.jujin.agent.market.port.StockCatalogPort;

/**
 * System-level routes — status, DAG, diagnostics metadata, SSE event stream, scheduler.
 */
public final class SystemHandlers {

    private SystemHandlers() {}

    public static final class Latest implements RouteHandler {
        private final DiagnosisStorePort store;
        private final com.jujin.agent.http.support.RequestAccounts requestAccounts;
        public Latest(@Inject DiagnosisStorePort store,
                      @Inject com.jujin.agent.http.support.RequestAccounts requestAccounts) {
            this.store = store; this.requestAccounts = requestAccounts;
        }
        @Override public void handle(HttpExchange ctx) throws Exception {
            String date = queryParam(ctx, "date");
            LocalDate d = ApiSupport.dateParam(date, LocalDate.now(), "date");
            var rows = store.queryRange(requestAccounts.id(), d.minusDays(1), d, 50);
            int buys = (int) rows.stream().filter(r ->
                "BUY".equals(r.get("decision")) || "OVERWEIGHT".equals(r.get("decision"))).count();
            int sells = (int) rows.stream().filter(r ->
                "SELL".equals(r.get("decision")) || "UNDERWEIGHT".equals(r.get("decision"))).count();
            ctx.sendJson(200, new com.jujin.agent.http.dto.AnalysisViews.LatestResult(
                rows.size(), buys, rows.size() - buys - sells, sells,
                rows.stream().map(com.jujin.agent.http.dto.AnalysisViews::historyRow).toList()));
        }
    }

    public static final class Stats implements RouteHandler {
        private final DiagnosisMemories memories;
        private final com.jujin.agent.http.support.RequestAccounts requestAccounts;
        public Stats(@Inject DiagnosisMemories memories, @Inject com.jujin.agent.http.support.RequestAccounts requestAccounts) { this.memories = memories; this.requestAccounts = requestAccounts; }
        @Override public void handle(HttpExchange ctx) throws Exception {
            ctx.sendJson(200, new com.jujin.agent.http.dto.MonitorViews.Stats(
                memories.forAccount(requestAccounts.id()).listEntries().size(), "CN,US,HK"));
        }
    }

    public static final class FullHealth implements RouteHandler {
        private final DiagnosisStorePort store;
        private final com.jujin.agent.storage.port.NewsPort newsCache;
        private final com.jujin.agent.http.support.RequestAccounts requestAccounts;
        public FullHealth(@Inject DiagnosisStorePort store,
                          @Inject com.jujin.agent.storage.port.NewsPort newsCache,
                          @Inject com.jujin.agent.http.support.RequestAccounts requestAccounts) {
            this.store = store; this.newsCache = newsCache; this.requestAccounts = requestAccounts;
        }
        @Override public void handle(HttpExchange ctx) throws Exception {
            String klineStore;
            try { store.query(requestAccounts.id(), "600519", 1); klineStore = "ok"; }
            catch (Exception e) { klineStore = "unavailable"; }
            // 修复：旧实现每次健康检查真实抓取一次新闻（打东财、慢端点）；改为本地 NewsCache 探测
            String newsCn;
            try {
                newsCn = newsCache.latestDate("600519")
                    .map(d -> "ok@" + d).orElse("no-cache");
            } catch (Exception e) { newsCn = "unavailable"; }
            ctx.sendJson(200, new com.jujin.agent.http.dto.MonitorViews.HealthAll(
                "running", klineStore, newsCn));
        }
    }

    public static final class Dag implements RouteHandler {
        private final PipelineAssembly assembly;
        public Dag(@Inject PipelineAssembly assembly) { this.assembly = assembly; }
        @Override public void handle(HttpExchange ctx) throws Exception {
            var g = assembly.getGraph();
            String puml = g.toPlantUml();
            ctx.setHeader("Content-Type", "text/plain;charset=utf-8");
            ctx.sendText(200, puml);
        }
    }

    /**
     * `GET /api/datafeed` —— 数据源健康。
     *
     * <p>此前 `?detail=adapters` 会把**整个响应换成另一种形状**（纯适配器 map）；
     * 同一路由两种形状让契约无法表达。现在主题与适配器一起返回，参数保留但不再改形状。
     */
    public static final class DataFeedInfo implements RouteHandler {
        private final MarketDataFeed dataFeed;
        public DataFeedInfo(@Inject MarketDataFeed dataFeed) { this.dataFeed = dataFeed; }
        @Override public void handle(HttpExchange ctx) throws Exception {
            var topics = new LinkedHashMap<String, com.jujin.agent.http.dto.MonitorViews.TopicHealth>();
            for (var e : dataFeed.healthCheck().entrySet()) {
                var v = e.getValue() instanceof Map<?, ?> m ? m : Map.of();
                topics.put(e.getKey(), new com.jujin.agent.http.dto.MonitorViews.TopicHealth(
                    v.get("registered") instanceof Boolean b ? b : null,
                    v.get("available") instanceof Boolean b ? b : null,
                    v.get("error") instanceof String s ? s : null));
            }
            var adapters = new LinkedHashMap<String, com.jujin.agent.http.dto.MonitorViews.AdapterHealth>();
            for (var e : dataFeed.adapterHealth().entrySet()) {
                var v = e.getValue() instanceof Map<?, ?> m ? m : Map.of();
                adapters.put(e.getKey(), new com.jujin.agent.http.dto.MonitorViews.AdapterHealth(
                    v.get("enabled") instanceof Boolean b ? b : null,
                    stringList(v.get("topics")),
                    stringList(v.get("markets")),
                    v.get("failures") instanceof Number n ? n.intValue() : 0,
                    v.get("lastFailure") instanceof String s ? s : null));
            }
            ctx.sendJson(200, new com.jujin.agent.http.dto.MonitorViews.DataFeedInfo(
                List.of("CN", "US", "HK"), adapters.size(), topics, adapters));
        }

        private static List<String> stringList(Object raw) {
            return raw instanceof List<?> list
                ? list.stream().map(String::valueOf).toList() : List.of();
        }
    }

    /**
     * `GET /api/data/sources` —— 运行时数据源台账（只读）。
     *
     * <p>与 `/api/datafeed` 的区别：按**注册顺序**返回扁平数组，字段用台账语义
     * （available / circuitOpen / routingEnabled / costTier / asOf / briefError），
     * 不带 legacy 的 enabled；`/api/datafeed` 形状保持不变。
     *
     * <p>**不触发任何上游请求**：只读 `MarketDataFeed.sources()` 的内存快照，不调 healthCheck/fetch。
     * 过滤后为空是 200 + 空数组（空结果不是错误）；非法 topic/market 是 400。
     */
    public static final class DataSources implements RouteHandler {
        private final MarketDataFeed dataFeed;
        public DataSources(@Inject MarketDataFeed dataFeed) { this.dataFeed = dataFeed; }

        @Override public void handle(HttpExchange ctx) throws Exception {
            // 先设缓存头：400 的非法参数响应也不能被缓存。
            ctx.setHeader("Cache-Control", "no-store");
            DataTopic topic = topicParam(queryParam(ctx, "topic"));
            Market market = marketParam(queryParam(ctx, "market"));
            var sources = dataFeed.sources().stream()
                .filter(s -> topic == null || s.topics().contains(topic))
                .filter(s -> market == null || s.markets().contains(market))
                .map(SystemHandlers::toDataSourceInfo)
                .toList();
            ctx.sendJson(200, new com.jujin.agent.http.dto.MonitorViews.DataSourceLedger(
                com.jujin.agent.market.source.SourceRouteProfile.names(), sources));
        }

        /** 空/null → 不过滤；未知值 → 400 并列出允许值。 */
        private static DataTopic topicParam(String raw) {
            if (raw == null || raw.isBlank()) return null;
            try {
                return DataTopic.valueOf(raw.strip().toUpperCase(java.util.Locale.ROOT));
            } catch (IllegalArgumentException e) {
                throw badRequest("无效 topic: " + raw + "（可选: "
                    + String.join(", ", java.util.Arrays.stream(DataTopic.values())
                        .map(Enum::name).toList()) + "）");
            }
        }

        /** 空/null → 不过滤；未知值 → 400。 */
        private static Market marketParam(String raw) {
            if (raw == null || raw.isBlank()) return null;
            try {
                return Market.valueOf(raw.strip().toUpperCase(java.util.Locale.ROOT));
            } catch (IllegalArgumentException e) {
                throw badRequest("无效市场: " + raw + "（可选 CN/US/HK）");
            }
        }
    }

    /** MarketDataFeed 台账条目 → HTTP DTO（时间转 ISO 字符串，错误只给脱敏摘要）。 */
    private static com.jujin.agent.http.dto.MonitorViews.DataSourceInfo toDataSourceInfo(
            MarketDataFeed.SourceInfo s) {
        return new com.jujin.agent.http.dto.MonitorViews.DataSourceInfo(
            s.id(), s.provider(), s.mode().name(), s.asOf().name(), s.costTier().name(),
            s.topics().stream().map(Enum::name).sorted().toList(),
            s.markets().stream().map(Enum::name).sorted().toList(),
            // 本版写库市场（CN-only）；空集 = 只读源（HK/US 写库暂停）
            s.writeBackMarkets().stream().map(Enum::name).sorted().toList(),
            s.registrationOrder(), s.available(), s.circuitOpen(), s.routingEnabled(),
            s.consecutiveFailures(), s.successCount(), s.failureCount(),
            s.lastSuccess() == null ? null : s.lastSuccess().toString(),
            s.lastFailure() == null ? null : s.lastFailure().toString(),
            s.lastLatencyMs(), s.briefError(), s.authEnv(), s.notes());
    }

    /** Health check — GET /api/analysis/health */
    public static final class Health implements RouteHandler {
        private final com.jujin.agent.llm.LlmHealthProbe probe;
        public Health(@Inject com.jujin.agent.llm.LlmHealthProbe probe) {
            this.probe = probe;
        }
        @Override public void handle(HttpExchange ctx) throws Exception {
            // 账户可能有自己的 key：健康检查必须按**当前账户**探测，
            // 否则只有账户 key 的部署会被前端预检误判为未配置。
            String account = com.jujin.agent.runtime.identity.RequestContext.current()
                .map(com.jujin.agent.runtime.identity.RequestAccount::accountId)
                .orElse(null);
            var health = probe.check(account);
            boolean configured = health.status() != com.jujin.agent.llm.LlmHealth.Status.MISSING_KEY;
            ctx.sendJson(200, new com.jujin.agent.http.dto.MonitorViews.AnalysisHealth(
                configured ? "ready" : "disabled",
                configured ? "configured" : "missing",
                health.status().name().toLowerCase(java.util.Locale.ROOT),
                java.time.Instant.now().toString(),
                health.latencyMs(), health.httpStatus(), "CN,US,HK"));
        }
    }

    /** Stock search — GET /api/search?q=xxx */
    public static final class Search implements RouteHandler {
        private final StockCatalogPort idx;
        public Search(@Inject StockCatalogPort idx) { this.idx = idx; }
        @Override public void handle(HttpExchange ctx) throws Exception {
            String q = queryParam(ctx, "q");
            if (q == null || q.isBlank()) {
                throw badRequest("缺少 q 参数");
            }
            // 修复：limit 非数字时容错回默认（旧实现 parseInt 抛 NFE → 500）
            int limit = Math.min(20, intParam(ctx, "limit", 10));
            var results = idx.search(q, limit).stream()
                .map(id -> {
                    var core = idx.getCore(id);
                    return new com.jujin.agent.http.dto.SearchViews.Hit(
                        id.code(), id.name(), id.market().name(),
                        core == null ? null : core.exchange().name(),
                        core == null ? null : core.board().name(),
                        core == null ? null : core.area());
                })
                .toList();
            ctx.sendJson(200, new com.jujin.agent.http.dto.SearchViews.Response(q, results.size(), results));
        }
    }

    /** SSE event stream — GET /api/events/stream（原 AppModule 内联 lambda 类化）。 */
    public static final class SseStream implements RouteHandler {
        private final SseBroadcaster sse;
        public SseStream(@Inject SseBroadcaster sse) { this.sse = sse; }
        @Override public void handle(HttpExchange ctx) throws Exception {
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

    /**
     * Scheduler status — GET /api/scheduler。
     *
     * <p>返回的是**集群视角**：leader/租约/本副本是否接受触发 + 跨副本最近 run。
     * 单看进程内 {@code TaskProgress} 在多副本下会漏掉"另一个副本跑完了"。
     */
    public static final class SchedulerStatus implements RouteHandler {
        private final ScheduleManager scheduler;
        private final com.jujin.agent.scheduler.SchedulerCoordinator coordinator;
        public SchedulerStatus(@Inject ScheduleManager scheduler,
                               @Inject com.jujin.agent.scheduler.SchedulerCoordinator coordinator) {
            this.scheduler = scheduler;
            this.coordinator = coordinator;
        }
        @Override public void handle(HttpExchange ctx) throws Exception {
            var coord = coordinator.status(20);
            var tasks = scheduler.status().stream()
                .map(t -> new com.jujin.agent.http.dto.ScheduleViews.TaskInfo(
                    strOf(t.get("id")), strOf(t.get("cron")), strOf(t.get("nextRun")),
                    strOf(t.get("lastRan")),
                    t.get("lastDurationMs") instanceof Number n ? n.longValue() : null,
                    t.get("lastOk") instanceof Boolean b ? b : null))
                .toList();
            @SuppressWarnings("unchecked")
            var recentRuns = ((java.util.List<Map<String, Object>>) coord.getOrDefault("recentRuns", java.util.List.of()))
                .stream()
                .map(r -> new com.jujin.agent.http.dto.ScheduleViews.RecentRun(
                    strOf(r.get("job")), strOf(r.get("runId")), strOf(r.get("owner")),
                    strOf(r.get("startedAt")), strOf(r.get("finishedAt")),
                    strOf(r.get("status")), strOf(r.get("error"))))
                .toList();
            ctx.sendJson(200, new com.jujin.agent.http.dto.ScheduleViews.Status(
                scheduler.isRunning(), strOf(coord.get("mode")),
                Boolean.TRUE.equals(coord.get("leader")), strOf(coord.get("owner")),
                strOf(coord.get("leaseExpiresAt")), Boolean.TRUE.equals(coord.get("accepting")),
                recentRuns, strOf(coord.get("runsError")), tasks));
        }
    }

    /** Scheduler manual trigger — POST /api/scheduler/{id}/run。 */
    public static final class SchedulerRun implements RouteHandler {
        private final ScheduleManager scheduler;
        public SchedulerRun(@Inject ScheduleManager scheduler) { this.scheduler = scheduler; }
        @Override public void handle(HttpExchange ctx) throws Exception {
            String id = pathVar(ctx, "id");
            var result = scheduler.runNow(id);
            var view = new com.jujin.agent.http.dto.ScheduleViews.RunNow(
                strOf(result.get("status")), strOf(result.get("runId")),
                strOf(result.get("note")), strOf(result.get("reason")), strOf(result.get("error")));
            boolean unknownTask = result.containsKey("error") && !result.containsKey("status");
            ctx.sendJson(unknownTask ? 400 : 200, view);
        }
    }

    /**
     * 任务进度查询 —— `GET /api/scheduler/{id}/status`（单个）或 `/api/scheduler/status`（全部）。
     *
     * <p>存在的理由：`collect` 是 60~90 分钟的异步任务，触发后原本**完全没有可观察性**，
     * 用户问"跑到哪了"只能翻日志。现在这里是可查询的事实。
     */
    public static final class TaskProgressStatus implements RouteHandler {
        private static com.jujin.agent.http.dto.ScheduleViews.Progress progress(
                com.jujin.agent.scheduler.TaskProgress.Snapshot s) {
            return new com.jujin.agent.http.dto.ScheduleViews.Progress(
                s.task(), s.running(), s.phase(), s.completedSteps(), s.elapsedSeconds(),
                s.startedAt() == null ? null : s.startedAt().toString(),
                s.lastOk(), s.lastDurationMs(), s.lastError(), s.describe());
        }

        @Override public void handle(HttpExchange ctx) throws Exception {
            String id = pathVar(ctx, "id");
            if (id == null || id.isBlank()) {
                var all = new java.util.LinkedHashMap<String, com.jujin.agent.http.dto.ScheduleViews.Progress>();
                com.jujin.agent.scheduler.TaskProgress.all().forEach((k, v) -> all.put(k, progress(v)));
                ctx.sendJson(200, new com.jujin.agent.http.dto.ScheduleViews.AllProgress(all));
                return;
            }
            ctx.sendJson(200, progress(com.jujin.agent.scheduler.TaskProgress.snapshot(id)));
        }
    }

    /**
     * 用户定时任务 —— `GET /api/schedules`（列表）、`POST /api/schedules`（创建）、
     * `DELETE /api/schedules/{id}`（取消）、`GET /api/schedules/{id}/runs`（历史）。
     *
     * <p>为什么 HTTP 与工具并存：agent 用工具"建"，人要能看到/停掉（不能只能通过对话）。
     */
    public static final class SchedulesHandler implements RouteHandler {
        private final com.jujin.agent.scheduler.ScheduleService service;
        private final com.jujin.agent.scheduler.port.ScheduleStorePort store;
        private final com.jujin.agent.http.support.RequestAccounts requestAccounts;
        public SchedulesHandler(@Inject com.jujin.agent.scheduler.ScheduleService service,
                                @Inject com.jujin.agent.scheduler.port.ScheduleStorePort store,
                                @Inject com.jujin.agent.http.support.RequestAccounts requestAccounts) {
            this.service = service; this.store = store; this.requestAccounts = requestAccounts;
        }
        @Override public void handle(HttpExchange ctx) throws Exception {
            String id = pathVar(ctx, "id");
            String method = ctx.method();
            String accountId = requestAccounts.id();
            if ("POST".equalsIgnoreCase(method) && (id == null || id.isBlank())) {
                @SuppressWarnings("unchecked")
                Map<String, Object> body = ctx.bodyAsJson(Map.class);
                String name = body == null ? null : strOf(body.get("name"));
                String prompt = body == null ? null : strOf(body.get("prompt"));
                String cron = body == null ? null : strOf(body.get("cron"));
                String condition = body == null ? null : strOf(body.get("condition"));
                if (name == null || prompt == null || cron == null) {
                    ctx.sendJson(400, Map.of("error", "需要 name / prompt / cron"));
                    return;
                }
                ctx.sendJson(200, new com.jujin.agent.http.dto.ScheduleViews.Created(
                    service.create(accountId, name, prompt, cron,
                        condition == null ? "ALWAYS" : condition)));
                return;
            }
            if ("POST".equalsIgnoreCase(method) && id != null && !id.isBlank()) {
                Map<String, Object> body = null;
                try {
                    body = ctx.bodyAsJson(Map.class);
                } catch (RuntimeException | java.io.IOException ignored) {
                    // 旧客户端不带 body：按“恢复”处理，保持兼容。
                }
                if (body != null && Boolean.TRUE.equals(body.get("paused"))) {
                    boolean paused = service.pause(accountId, id);
                    ctx.sendJson(paused ? 200 : 404,
                        new com.jujin.agent.http.dto.ScheduleViews.Paused(paused));
                    return;
                }
                boolean resumed = service.resume(accountId, id);
                ctx.sendJson(resumed ? 200 : 404,
                    new com.jujin.agent.http.dto.ScheduleViews.Resumed(resumed));
                return;
            }
            if ("DELETE".equalsIgnoreCase(method)) {
                boolean cancelled = service.cancel(accountId, id);
                ctx.sendJson(cancelled ? 200 : 404,
                    new com.jujin.agent.http.dto.ScheduleViews.Cancelled(cancelled));
                return;
            }
            // GET：列表
            var list = new java.util.ArrayList<com.jujin.agent.http.dto.ScheduleViews.Item>();
            for (var s : store.list(accountId)) {
                var d = store.describe(s);
                list.add(new com.jujin.agent.http.dto.ScheduleViews.Item(
                    strOf(d.get("id")), strOf(d.get("name")), strOf(d.get("cron")),
                    Boolean.TRUE.equals(d.get("paused")), strOf(d.get("prompt")),
                    strOf(d.get("nextFireAt")), strOf(d.get("lastFiredAt")),
                    strOf(d.get("lastStatus")), strOf(d.get("lastError")),
                    d.get("failureCount") instanceof Number n ? n.intValue() : 0,
                    Boolean.TRUE.equals(d.get("autoDisabled"))));
            }
            ctx.sendJson(200, new com.jujin.agent.http.dto.ScheduleViews.ListResult(list));
        }
    }

    /** 手动运行一次用户定时任务 —— `POST /api/schedules/{id}/run`。 */
    public static final class RunSchedule implements RouteHandler {
        private final com.jujin.agent.scheduler.ScheduleRunner runner;
        private final com.jujin.agent.scheduler.port.ScheduleStorePort store;
        private final com.jujin.agent.account.port.AccountDirectoryPort accounts;
        private final com.jujin.agent.http.support.RequestAccounts requestAccounts;
        private final java.util.Set<String> running = java.util.concurrent.ConcurrentHashMap.newKeySet();

        public RunSchedule(@Inject com.jujin.agent.scheduler.ScheduleRunner runner,
                           @Inject com.jujin.agent.scheduler.port.ScheduleStorePort store,
                           @Inject com.jujin.agent.account.port.AccountDirectoryPort accounts,
                           @Inject com.jujin.agent.http.support.RequestAccounts requestAccounts) {
            this.runner = runner;
            this.store = store;
            this.accounts = accounts;
            this.requestAccounts = requestAccounts;
        }

        @Override public void handle(HttpExchange ctx) throws Exception {
            String id = pathVar(ctx, "id");
            if (id == null || id.isBlank()) throw badRequest("缺少 scheduleId");
            String accountId = requestAccounts.id();
            var s = store.get(accountId, id);
            if (s == null) {
                ctx.sendJson(404, Map.of("error", "没有这个定时任务：" + id));
                return;
            }
            var account = accounts.find(accountId).orElse(null);
            if (account == null) {
                ctx.sendJson(404, Map.of("error", "账户不存在：" + accountId));
                return;
            }
            if (!running.add(id)) {
                ctx.sendJson(409, new com.jujin.agent.http.dto.ScheduleViews.Started(
                    id, false, null, "任务已在手动运行"));
                return;
            }
            Thread.ofVirtual().name("schedule-manual-" + id).start(() -> {
                try {
                    runner.fire(account, s, "manual");
                } catch (RuntimeException e) {
                    // 失败已由 runner 写入 last_error / run 记录；这里只防线程泄漏
                } finally {
                    running.remove(id);
                }
            });
            ctx.sendJson(202, new com.jujin.agent.http.dto.ScheduleViews.Started(
                id, true, null, "已提交手动运行；结果写入任务运行历史"));
        }
    }

    /** 暂停用户定时任务 —— `POST /api/schedules/{id}/pause`。 */
    public static final class PauseSchedule implements RouteHandler {
        private final com.jujin.agent.scheduler.ScheduleService service;
        private final com.jujin.agent.http.support.RequestAccounts requestAccounts;
        public PauseSchedule(@Inject com.jujin.agent.scheduler.ScheduleService service,
                             @Inject com.jujin.agent.http.support.RequestAccounts requestAccounts) {
            this.service = service;
            this.requestAccounts = requestAccounts;
        }
        @Override public void handle(HttpExchange ctx) throws Exception {
            String id = pathVar(ctx, "id");
            if (id == null || id.isBlank()) throw badRequest("缺少 scheduleId");
            boolean paused = service.pause(requestAccounts.id(), id);
            ctx.sendJson(paused ? 200 : 404,
                new com.jujin.agent.http.dto.ScheduleViews.Paused(paused));
        }
    }

    /** 运行历史 —— `GET /api/schedules/{id}/runs`。 */
    public static final class ScheduleRunsHandler implements RouteHandler {
        private final com.jujin.agent.scheduler.port.ScheduleStorePort store;
        private final com.jujin.agent.http.support.RequestAccounts requestAccounts;
        public ScheduleRunsHandler(@Inject com.jujin.agent.scheduler.port.ScheduleStorePort store,
                                   @Inject com.jujin.agent.http.support.RequestAccounts requestAccounts) {
            this.store = store; this.requestAccounts = requestAccounts;
        }
        @Override public void handle(HttpExchange ctx) throws Exception {
            String id = pathVar(ctx, "id");
            var runs = store.runs(requestAccounts.id(), id, 20);
            var out = new java.util.ArrayList<com.jujin.agent.http.dto.ScheduleViews.RunItem>();
            for (var r : runs) {
                out.add(new com.jujin.agent.http.dto.ScheduleViews.RunItem(
                    r.id(), r.ok(), java.time.Instant.ofEpochMilli(r.firedAt()).toString(),
                    r.resultText() == null ? "" : r.resultText(),
                    r.error() == null ? "" : r.error()));
            }
            ctx.sendJson(200, new com.jujin.agent.http.dto.ScheduleViews.Runs(id, out));
        }
    }

    private static String strOf(Object o) {
        return o == null ? null : String.valueOf(o).strip();
    }

    /** 策略插件自检 — GET /api/strategy/health?mode=quick|full（默认 quick，5 分钟缓存）。 */
    public static final class StrategyHealth implements RouteHandler {
        private final com.jujin.agent.analysis.StrategyHealthService health;
        public StrategyHealth(@Inject com.jujin.agent.analysis.StrategyHealthService health) {
            this.health = health;
        }
        @Override public void handle(HttpExchange ctx) throws Exception {
            boolean full = "full".equals(queryParam(ctx, "mode"));
            var results = full ? health.fullChecks() : health.quickChecks();
            var strategies = new LinkedHashMap<String, com.jujin.agent.http.dto.MonitorViews.StrategyCheck>();
            for (var e : results.entrySet()) {
                var r = e.getValue();
                strategies.put(e.getKey(), new com.jujin.agent.http.dto.MonitorViews.StrategyCheck(
                    r.ok(),
                    r.ok() ? (r.warnings().isEmpty() ? "ok" : "warning") : "disabled",
                    r.warnings(), r.errors()));
            }
            ctx.sendJson(200, new com.jujin.agent.http.dto.MonitorViews.StrategyHealthView(
                full ? "full" : "quick", health.disabledIds(), strategies));
        }
    }
}
