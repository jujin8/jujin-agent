package com.jujin.agent.http.handlers.runtime;

import com.jujin.agent.runtime.run.RunId;
import com.jujin.agent.runtime.run.RunStatus;
import com.jujin.agent.runtime.run.RunStore;
import com.jujin.agent.http.support.RequestAccounts;
import com.jujin.freeway.http.HttpExchange;
import com.jujin.freeway.http.route.RouteHandler;
import com.jujin.freeway.ioc.annotation.Inject;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

import static com.jujin.agent.http.support.ApiSupport.badRequest;
import static com.jujin.agent.http.support.ApiSupport.notFound;
import static com.jujin.agent.http.support.ApiSupport.pathVar;

/**
 * 长任务（run）的查询与取消 —— 界面上"那个深挖跑到哪了"由此而来。
 *
 * <p>设计口径与工具面一致：**七种状态的措辞必须彼此可区分**。HTTP 这层只给结构化事实
 * （status/step/stepsDone/elapsed/summary/error），把"怎么说人话"留给界面；
 * 但状态本身就是分类，不需要前端再猜。
 */
public final class RunHandlers {

    private RunHandlers() {}

    /** GET /api/runs/{id} */
    public static final class GetRun implements RouteHandler {
        private final RunStore runs;
        private final RequestAccounts accounts;

        public GetRun(@Inject RunStore runs, @Inject RequestAccounts accounts) {
            this.runs = runs;
            this.accounts = accounts;
        }

        @Override public void handle(HttpExchange ctx) throws Exception {
            var handle = owned(runs, accounts, parse(pathVar(ctx, "id")))
                .orElseThrow(() -> notFound("没有这个 run"));
            var out = new LinkedHashMap<String, Object>();
            out.put("runId", handle.id().value());
            out.put("kind", handle.kind());
            out.put("title", handle.title());
            out.put("status", handle.status().name());
            out.put("terminal", handle.terminal());
            out.put("executed", handle.status().executed());
            out.put("currentStep", handle.currentStep());
            out.put("stepsDone", handle.stepsDone());
            out.put("elapsedMs", handle.elapsedMillis(Instant.now()));
            out.put("summary", handle.summary());
            out.put("error", handle.error());
            ctx.sendJson(200, out);
        }
    }

    /**
     * POST /api/runs/{id}/cancel
     *
     * <p>成功 200；已终态 409（**不是错误，是既成事实** —— 让客户端据此提示"已经结束了"，
     * 而不是重试）；不存在 404。
     */
    public static final class CancelRun implements RouteHandler {
        private final RunStore runs;
        private final RequestAccounts accounts;

        public CancelRun(@Inject RunStore runs, @Inject RequestAccounts accounts) {
            this.runs = runs;
            this.accounts = accounts;
        }

        @Override public void handle(HttpExchange ctx) throws Exception {
            var id = parse(pathVar(ctx, "id"));
            var before = owned(runs, accounts, id)
                .orElseThrow(() -> notFound("没有这个 run"));
            boolean cancelled = runs.cancel(id, "已取消：用户主动停止");
            if (!cancelled) {
                var now = runs.get(id).orElse(before);
                var body = new LinkedHashMap<String, Object>();
                body.put("runId", id.value());
                body.put("status", now.status().name());
                body.put("cancelled", false);
                body.put("message", "已结束的任务无法取消");
                ctx.sendJson(409, body);
                return;
            }
            var after = runs.get(id).orElseThrow();
            ctx.sendJson(200, Map.of(
                "runId", id.value(),
                "status", after.status().name(),
                "cancelled", true,
                // 说清语义：结果不再采用，但任务本身会跑到自然结束
                "message", "结果不再采用；正在跑的任务会跑到自然结束"));
        }
    }

    /** 只按当前请求账户取 run；不存在与不属于当前账户统一 404，避免泄漏存在性。 */
    private static java.util.Optional<com.jujin.agent.runtime.run.RunHandle> owned(
            RunStore runs, RequestAccounts accounts, RunId id) {
        String account = accounts.id();
        return runs.get(id).filter(h -> account != null && account.equals(h.accountId()));
    }

    private static RunId parse(String raw) {
        try {
            return RunId.of(raw);
        } catch (IllegalArgumentException e) {
            throw badRequest(e.getMessage());
        }
    }
}
