package com.jujin.agent.local.http.handler;

import com.jujin.agent.storage.MarketTime;

import com.jujin.agent.assess.run.DiagnosisReplayRunService;
import com.jujin.agent.account.port.WatchlistPort;
import com.jujin.agent.runtime.run.RunHandle;
import com.jujin.agent.runtime.run.RunId;
import com.jujin.agent.runtime.run.RunStatus;
import com.jujin.agent.storage.Market;
import com.jujin.agent.http.support.RequestAccounts;
import com.jujin.freeway.http.HttpExchange;
import com.jujin.freeway.http.route.RouteHandler;
import com.jujin.freeway.ioc.annotation.Inject;

import java.time.Instant;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static com.jujin.agent.http.support.ApiSupport.badRequest;
import static com.jujin.agent.http.support.ApiSupport.dateParam;
import static com.jujin.agent.http.support.ApiSupport.marketParam;
import static com.jujin.agent.http.support.ApiSupport.notFound;
import static com.jujin.agent.http.support.ApiSupport.pathVar;
import static com.jujin.agent.http.support.ApiSupport.queryParam;
import static com.jujin.agent.http.support.AnalysisSerialization.Serialize.decode;

/**
 * LLM 历史重放（{@code diagnosis-replay}）的异步接口。
 *
 * <p><b>与 quant 组合回测严格分开</b>：这里每个交易日跑一次完整 LLM 诊断，
 * 回答"这套分析师在历史上会怎么判断"；组合回测在 {@code /api/backtest/*}，
 * 有仓位/手续费/滑点。两者不再共用路由，也不再共用同一个 GET 长请求。
 *
 * <p>提交返回 202 + {@code runId}；进度/取消走通用 run 接口或这里的便捷端点。
 */
public final class AnalysisReplayHandlers {

    private AnalysisReplayHandlers() {}

    /** POST /api/diagnosis-replay/{code} — 提交单股重放。 */
    public static final class SubmitOne implements RouteHandler {
        private final DiagnosisReplayRunService service;
        private final RequestAccounts accounts;

        public SubmitOne(@Inject DiagnosisReplayRunService service, @Inject RequestAccounts accounts) {
            this.service = service;
            this.accounts = accounts;
        }

        @Override public void handle(HttpExchange ctx) throws Exception {
            String code = decode(pathVar(ctx, "code"));
            Market market = Market.detect(code);
            if (market != Market.CN) {
                throw badRequest("LLM 重放仅支持 A 股；组合回测请用 POST /api/backtest/run");
            }
            submit(ctx, service, accounts, new DiagnosisReplayRunService.Request(market,
                List.of(code), from(ctx), to(ctx)));
        }
    }

    /** POST /api/diagnosis-replay/batch/{market} — 提交自选股批量重放。 */
    public static final class SubmitBatch implements RouteHandler {
        private final DiagnosisReplayRunService service;
        private final WatchlistPort watchlist;
        private final RequestAccounts accounts;

        public SubmitBatch(@Inject DiagnosisReplayRunService service, @Inject WatchlistPort watchlist,
                           @Inject RequestAccounts accounts) {
            this.service = service;
            this.watchlist = watchlist;
            this.accounts = accounts;
        }

        @Override public void handle(HttpExchange ctx) throws Exception {
            Market market = marketParam(pathVar(ctx, "market"));
            var stocks = watchlist.load(accounts.id(), market);
            com.jujin.agent.http.AnalysisLimits.requireDiagnosisBatch(stocks.size(), "自选股批量重放");
            submit(ctx, service, accounts, new DiagnosisReplayRunService.Request(market,
                List.copyOf(stocks), from(ctx), to(ctx)));
        }
    }

    /** GET /api/diagnosis-replay/runs/{runId} — 状态 +（成功时）结果。 */
    public static final class Status implements RouteHandler {
        private final DiagnosisReplayRunService service;
        private final RequestAccounts accounts;

        public Status(@Inject DiagnosisReplayRunService service, @Inject RequestAccounts accounts) {
            this.service = service;
            this.accounts = accounts;
        }

        @Override public void handle(HttpExchange ctx) throws Exception {
            var id = parseRunId(pathVar(ctx, "runId"));
            var handle = service.find(accounts.id(), id)
                .orElseThrow(() -> notFound("没有这个 LLM 重放任务"));
            var body = runJson(handle);
            var result = service.result(accounts.id(), id);
            if (result.isPresent()) {
                body.put("result", result.get());
                body.put("resultAvailable", true);
            } else {
                body.put("resultAvailable", false);
            }
            ctx.sendJson(200, body);
        }
    }

    /** POST /api/diagnosis-replay/runs/{runId}/cancel — 取消。 */
    public static final class Cancel implements RouteHandler {
        private final DiagnosisReplayRunService service;
        private final RequestAccounts accounts;

        public Cancel(@Inject DiagnosisReplayRunService service, @Inject RequestAccounts accounts) {
            this.service = service;
            this.accounts = accounts;
        }

        @Override public void handle(HttpExchange ctx) throws Exception {
            var id = parseRunId(pathVar(ctx, "runId"));
            var before = service.find(accounts.id(), id)
                .orElseThrow(() -> notFound("没有这个 LLM 重放任务"));
            if (!service.cancel(accounts.id(), id)) {
                var now = service.find(accounts.id(), id).orElse(before);
                ctx.sendJson(409, Map.of(
                    "runId", id.value(),
                    "status", now.status().name(),
                    "cancelled", false,
                    "message", "已结束的任务无法取消"));
                return;
            }
            var after = service.find(accounts.id(), id).orElse(before);
            ctx.sendJson(200, Map.of(
                "runId", id.value(),
                "status", after.status().name(),
                "cancelled", true,
                "message", "取消信号已提交；最多再跑完当前交易日的那次诊断"));
        }
    }

    /** GET /api/diagnosis-replay/runs/{runId}/csv — 成功结束后导出 CSV。 */
    public static final class Csv implements RouteHandler {
        private final DiagnosisReplayRunService service;
        private final RequestAccounts accounts;

        public Csv(@Inject DiagnosisReplayRunService service, @Inject RequestAccounts accounts) {
            this.service = service;
            this.accounts = accounts;
        }

        @Override public void handle(HttpExchange ctx) throws Exception {
            var id = parseRunId(pathVar(ctx, "runId"));
            var handle = service.find(accounts.id(), id)
                .orElseThrow(() -> notFound("没有这个 LLM 重放任务"));
            var result = service.result(accounts.id(), id);
            if (handle.status() != RunStatus.SUCCEEDED || result.isEmpty()) {
                ctx.sendJson(409, Map.of(
                    "runId", id.value(),
                    "status", handle.status().name(),
                    "error", "任务尚未成功结束，结果 CSV 不可用"));
                return;
            }
            var stocks = stocksOf(result.get());
            ctx.sendJson(200, Map.of("csv", csv(stocks), "count", stocks.size()));
        }
    }

    // ── 内部 ────────────────────────────────────────────────

    private static void submit(HttpExchange ctx, DiagnosisReplayRunService service,
                               RequestAccounts accounts, DiagnosisReplayRunService.Request req)
            throws Exception {
        DiagnosisReplayRunService.Submission submission;
        try {
            submission = service.submit(accounts.id(), req);
        } catch (IllegalArgumentException e) {
            throw badRequest(e.getMessage());
        }
        var est = submission.estimate();
        var handle = submission.handle();
        var m = new LinkedHashMap<String, Object>();
        m.put("runId", handle.id().value());
        m.put("kind", handle.kind());
        m.put("status", handle.status().name());
        m.put("market", req.market().name());
        m.put("from", req.from().toString());
        m.put("to", req.to().toString());
        m.put("stocks", est.stocks());
        m.put("estimatedDiagnoses", est.diagnoses());
        m.put("estimatedLlmCalls", est.estimatedLlmCalls());
        m.put("budgetDiagnoses", DiagnosisReplayRunService.MAX_TOTAL_DIAGNOSES);
        m.put("statusUrl", "/api/runs/" + handle.id().value());
        m.put("resultUrl", "/api/diagnosis-replay/runs/" + handle.id().value());
        m.put("cancelUrl", "/api/diagnosis-replay/runs/" + handle.id().value() + "/cancel");
        m.put("note", "已提交；每交易日一次完整 LLM 诊断，按 estimatedLlmCalls 估算成本");
        ctx.sendJson(202, m);
    }

    private static LocalDate from(HttpExchange ctx) {
        return dateParam(queryParam(ctx, "from"), MarketTime.today().minusMonths(1), "from");
    }

    private static LocalDate to(HttpExchange ctx) {
        return dateParam(queryParam(ctx, "to"), MarketTime.today(), "to");
    }

    private static Map<String, Object> runJson(RunHandle h) {
        var m = new LinkedHashMap<String, Object>();
        m.put("runId", h.id().value());
        m.put("kind", h.kind());
        m.put("title", h.title());
        m.put("status", h.status().name());
        m.put("terminal", h.terminal());
        m.put("currentStep", h.currentStep());
        m.put("stepsDone", h.stepsDone());
        m.put("elapsedMs", h.elapsedMillis(Instant.now()));
        m.put("summary", h.summary());
        m.put("error", h.error());
        return m;
    }

    private static RunId parseRunId(String raw) {
        try {
            return RunId.of(raw);
        } catch (IllegalArgumentException e) {
            throw badRequest(e.getMessage());
        }
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> stocksOf(Map<String, Object> result) {
        return (List<Map<String, Object>>) result.getOrDefault("stocks", List.of());
    }

    @SuppressWarnings("unchecked")
    private static String csv(List<Map<String, Object>> stocks) {
        var sb = new StringBuilder("code,decision,runs,wins,winRate,avgReturn\n");
        for (var s : stocks) {
            var rows = (List<Map<String, Object>>) s.getOrDefault("results", List.of());
            String decision = rows.isEmpty() ? "" : String.valueOf(rows.get(0).get("decision"));
            sb.append(s.get("code")).append(',').append(decision)
                .append(',').append(number(s.get("totalRuns")))
                .append(',').append(number(s.get("wins")))
                .append(',').append(percent(s.get("winRate"), "%.1f%%"))
                .append(',').append(percent(s.get("avgReturn"), "%+.2f%%"))
                .append('\n');
        }
        return sb.toString();
    }

    private static String number(Object v) {
        return v instanceof Number n ? String.valueOf(n.intValue()) : "0";
    }

    private static String percent(Object v, String fmt) {
        double d = v instanceof Number n ? n.doubleValue() * 100 : 0;
        return String.format(fmt, d);
    }

}
