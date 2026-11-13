package com.jujin.agent.web.handler;

import com.jujin.agent.judgment.PlaybookGenerator;
import com.jujin.agent.web.support.RequestAccounts;
import com.jujin.agent.storage.port.PlaybookLifecyclePort;
import com.jujin.freeway.http.HttpExchange;
import com.jujin.freeway.http.route.RouteHandler;
import com.jujin.freeway.ioc.annotation.Inject;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;
import com.jujin.agent.storage.model.PlaybookEntry;

/**
 * 心法库接口 —— 「反省 → 心法」这条链的对外面。
 *
 * <p>`GET /api/playbook?status=` 列表；`POST /api/playbook/generate` 从判责生成候选；
 * `POST /api/playbook/{id}/verify` 时间外检验；`POST /api/playbook/{id}/activate` 生效；
 * `POST /api/playbook/{id}/retire` 撤回。
 *
 * <p>**状态只能单向推进**（candidate→verified→active→retired），所以每个动作都是显式端点，
 * 不存在"顺手改一下心法"的入口。
 */
public final class PlaybookHandlers {

    private PlaybookHandlers() {}

    public static final class ListEntries implements RouteHandler {
        private final PlaybookLifecyclePort playbook;
        private final RequestAccounts requestAccounts;
        @Inject public ListEntries(PlaybookLifecyclePort playbook, RequestAccounts requestAccounts) {
            this.playbook = playbook; this.requestAccounts = requestAccounts;
        }
        @Override public void handle(HttpExchange ctx) throws Exception {
            String accountId = requestAccounts.id();
            String status = ctx.queryParam("status").orElse(null);
            var rows = new ArrayList<Map<String, Object>>();
            for (var e : playbook.list(accountId, status)) {
                var m = new LinkedHashMap<String, Object>();
                m.put("id", e.id());
                m.put("role", e.role());
                m.put("slice", e.sliceKey());
                m.put("stance", e.stance());
                m.put("status", e.status());
                m.put("version", e.version());
                m.put("finding", e.finding());
                m.put("rule", e.rule());
                m.put("samples", e.evidenceSamples());
                m.put("hits", e.evidenceHits());
                m.put("avgRet", e.evidenceAvgRet());
                m.put("holdoutSamples", e.holdoutSamples());
                m.put("holdoutHitRate", e.holdoutHitRate());
                m.put("verifyNote", e.verifyNote());
                rows.add(m);
            }
            ctx.sendJson(200, Map.of("account", accountId, "entries", rows,
                "notes", java.util.List.of(
                    "只有 status=active 的条目会进分析师 prompt",
                    "candidate → verify（时间外检验）→ activate；rejected 保留以不重复提同一假设")));
        }
    }

    public static final class Generate implements RouteHandler {
        private final PlaybookGenerator generator;
        private final RequestAccounts requestAccounts;
        @Inject public Generate(PlaybookGenerator generator, RequestAccounts requestAccounts) {
            this.generator = generator; this.requestAccounts = requestAccounts;
        }
        @Override public void handle(HttpExchange ctx) throws Exception {
            String accountId = requestAccounts.id();
            var g = generator.generate(accountId);
            ctx.sendJson(200, Map.of("account", accountId, "scanned", g.scanned(),
                "created", g.created(), "skipped", g.skipped()));
        }
    }

    public static final class Verify implements RouteHandler {
        private final PlaybookGenerator generator;
        private final PlaybookLifecyclePort playbook;
        private final RequestAccounts requestAccounts;
        @Inject public Verify(PlaybookGenerator generator, PlaybookLifecyclePort playbook,
                              RequestAccounts requestAccounts) {
            this.generator = generator; this.playbook = playbook; this.requestAccounts = requestAccounts;
        }
        @Override public void handle(HttpExchange ctx) throws Exception {
            String accountId = requestAccounts.id();
            String id = com.jujin.agent.web.support.ApiSupport.pathVar(ctx, "id");
            var e = playbook.get(accountId, id);
            if (e == null) {
                ctx.sendJson(404, Map.of("error", "没有这条心法：" + id));
                return;
            }
            if (!"candidate".equals(e.status())) {
                ctx.sendJson(409, Map.of("error", "只有 candidate 可以验证，当前 " + e.status()));
                return;
            }
            var v = generator.verify(accountId, e);
            playbook.recordVerification(accountId, id, v.pass(), v.note(),
                v.holdoutSamples(), v.holdoutHitRate());
            ctx.sendJson(200, Map.of("id", id, "pass", v.pass(), "note", v.note(),
                "holdoutSamples", v.holdoutSamples() == null ? 0 : v.holdoutSamples(),
                "holdoutHitRate", v.holdoutHitRate() == null ? -1 : v.holdoutHitRate()));
        }
    }

    public static final class Activate implements RouteHandler {
        private final PlaybookLifecyclePort playbook;
        private final RequestAccounts requestAccounts;
        @Inject public Activate(PlaybookLifecyclePort playbook, RequestAccounts requestAccounts) {
            this.playbook = playbook; this.requestAccounts = requestAccounts;
        }
        @Override public void handle(HttpExchange ctx) throws Exception {
            String accountId = requestAccounts.id();
            String id = com.jujin.agent.web.support.ApiSupport.pathVar(ctx, "id");
            boolean ok = playbook.activate(accountId, id);
            ctx.sendJson(ok ? 200 : 409, Map.of("id", id, "activated", ok,
                "note", ok ? "已生效（下一轮诊断起进 prompt）" : "只有 verified 可以生效"));
        }
    }

    public static final class Retire implements RouteHandler {
        private final PlaybookLifecyclePort playbook;
        private final RequestAccounts requestAccounts;
        @Inject public Retire(PlaybookLifecyclePort playbook, RequestAccounts requestAccounts) {
            this.playbook = playbook; this.requestAccounts = requestAccounts;
        }
        @Override public void handle(HttpExchange ctx) throws Exception {
            String accountId = requestAccounts.id();
            String id = com.jujin.agent.web.support.ApiSupport.pathVar(ctx, "id");
            String why = ctx.queryParam("reason").orElse("手动撤回");
            boolean ok = playbook.retire(accountId, id, why);
            ctx.sendJson(ok ? 200 : 409, Map.of("id", id, "retired", ok));
        }
    }
}
