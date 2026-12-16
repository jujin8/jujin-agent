package com.jujin.agent.http.handler;

import static com.jujin.agent.http.support.ApiSupport.badRequest;
import static com.jujin.agent.http.support.ApiSupport.pathVar;
import static com.jujin.agent.http.support.ApiSupport.queryParam;

import com.jujin.agent.session.SessionStore;
import com.jujin.agent.session.SessionStorePort;
import com.jujin.agent.harness.session.SessionHub;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.http.HttpExchange;
import com.jujin.freeway.http.route.RouteHandler;
import com.jujin.freeway.http.sse.SseEmitter;
import com.jujin.freeway.ioc.annotation.Inject;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;


/**
 * 会话 HITL 审批：待审批批次、逐项决策、工具授权。
 *
 * <p>从原 {@code SessionHandlers}（832 行）按职责拆出；路由与 DI 构造不变，
 * 只按会话生命周期/队列/审批/问题分组，降低单文件 review 与变更放大。
 */
public final class SessionApprovalHandlers {

    private SessionApprovalHandlers() {}

    /** `GET /api/sessions/{id}/approvals/pending` —— HITL 待审批批次。 */
    public static final class PendingApprovalList implements RouteHandler {
        private final com.jujin.agent.harness.approval.PendingApprovals approvals;
        private final com.jujin.agent.http.support.RequestAccounts requestAccounts;

        @Inject
        public PendingApprovalList(com.jujin.agent.harness.approval.PendingApprovals approvals,
                                   com.jujin.agent.http.support.RequestAccounts requestAccounts) {
            this.approvals = approvals;
            this.requestAccounts = requestAccounts;
        }

        @Override
        public void handle(HttpExchange ctx) throws Exception {
            String sessionId = pathVar(ctx, "id");
            if (sessionId == null || sessionId.isBlank()) throw badRequest("缺少会话 id");
            var account = requestAccounts.require();
            var pending = approvals.pending(account.accountId(), sessionId);
            if (pending.isEmpty()) {
                ctx.sendJson(200, Map.of("sessionId", sessionId, "pending", false));
                return;
            }
            ctx.sendJson(200, Map.of(
                "sessionId", sessionId,
                "pending", true,
                "approval", pending.get().toMap()));
        }
    }

    /**
     * `POST /api/sessions/{id}/approvals/{approvalId}/decide` —— 一次 tool call 的 HITL 决策。
     *
     * <p>整批 ASK 都决策后才 resume；只执行用户批准的原 tool call，不重跑原 user prompt。
     */
    public static final class DecideApproval implements RouteHandler {
        private final com.jujin.agent.harness.approval.PendingApprovals approvals;
        private final com.jujin.agent.harness.loop.TurnFactory turns;
        private final com.jujin.agent.http.support.RequestAccounts requestAccounts;

        @Inject
        public DecideApproval(com.jujin.agent.harness.approval.PendingApprovals approvals,
                              com.jujin.agent.harness.loop.TurnFactory turns,
                              com.jujin.agent.http.support.RequestAccounts requestAccounts) {
            this.approvals = approvals;
            this.turns = turns;
            this.requestAccounts = requestAccounts;
        }

        @Override
        @SuppressWarnings("unchecked")
        public void handle(HttpExchange ctx) throws Exception {
            String sessionId = pathVar(ctx, "id");
            String approvalId = pathVar(ctx, "approvalId");
            if (sessionId == null || sessionId.isBlank()) throw badRequest("缺少会话 id");
            if (approvalId == null || approvalId.isBlank()) throw badRequest("缺少 approvalId");
            Map<String, Object> body = ctx.bodyAsJson(Map.class);
            if (body == null) throw badRequest("需要 JSON 请求体");
            String callId = com.jujin.agent.http.support.ApiSupport.strField(
                body.get("callId"), "callId");
            if (callId == null || callId.isBlank()) throw badRequest("缺少 callId");
            Object rawGranted = body.get("granted");
            if (!(rawGranted instanceof Boolean granted)) throw badRequest("granted 必须是 boolean");

            var account = requestAccounts.require();
            var change = approvals.decide(account.accountId(), sessionId, approvalId, callId, granted);
            switch (change.outcome()) {
                case NOT_FOUND -> {
                    ctx.sendJson(404, Map.of(
                        "error", "待审批批次或调用不存在", "code", "APPROVAL_NOT_FOUND"));
                    return;
                }
                case CONFLICT -> {
                    ctx.sendJson(409, Map.of(
                        "error", "该调用已有不同决策", "code", "APPROVAL_CONFLICT"));
                    return;
                }
                case EXPIRED -> {
                    ctx.sendJson(409, Map.of(
                        "error", "审批已过期，请重新发起工具调用", "code", "APPROVAL_EXPIRED"));
                    return;
                }
                default -> { }
            }
            var snapshot = change.snapshot();
            if (!snapshot.allDecided()) {
                ctx.sendJson(200, Map.of(
                    "sessionId", sessionId,
                    "resumed", false,
                    "approval", snapshot.toMap()));
                return;
            }
            var claimError = new java.util.concurrent.atomic.AtomicReference<Throwable>();
            var outcome = turns.resumeApproval(account, sessionId, snapshot, true, () -> {
                try {
                    approvals.markResumed(account.accountId(), sessionId, approvalId);
                } catch (RuntimeException e) {
                    claimError.set(e);
                    throw e;
                }
            });
            if (claimError.get() != null) {
                ctx.sendJson(500, Map.of(
                    "error", "审批恢复状态落盘失败，工具未执行",
                    "code", "APPROVAL_RESUME_FAILED",
                    "resumed", false));
                return;
            }
            if (outcome.reason() != null) {
                // 会话忙等未开轮：决策保留，可稍后重试；不能假装已恢复。
                ctx.sendJson(409, Map.of(
                    "error", outcome.error() == null ? "会话忙" : outcome.error(),
                    "reason", outcome.reason().name().toLowerCase(java.util.Locale.ROOT),
                    "resumed", false));
                return;
            }
            // 审批期间队列被有意挂起；恢复完成后再在后台续跑，不能把响应线程占住。
            turns.drainAsync(account, sessionId, true);
            var out = new LinkedHashMap<String, Object>();
            out.put("sessionId", sessionId);
            out.put("resumed", true);
            out.put("turnId", outcome.turnId() == null ? "" : outcome.turnId());
            out.put("text", outcome.text() == null ? "" : outcome.text());
            out.put("awaitingUser", outcome.awaitingUser());
            out.put("stop", outcome.stop() == null ? "" : outcome.stop());
            ctx.sendJson(200, out);
        }
    }

    /**
     * `POST /api/sessions/{id}/approvals` —— 会话级审批答复。
     *
     * <p>body：{@code {"tool":"save_report","granted":true}}。授权后**同一会话内**
     * 该工具不再询问；用 {@code granted:false} 撤销。
     *
     * <p>local 只在内存（重启后重新问）；cloud 为多副本一致会落表，但带 TTL，
     * 归档/永久删除会清理，不会变成永久授权。
     */
    public static final class Approvals implements RouteHandler {
        private final com.jujin.agent.effects.ApprovalGrants grants;

        @Inject
        public Approvals(com.jujin.agent.effects.ApprovalGrants grants) {
            this.grants = grants;
        }

        @Override
        @SuppressWarnings("unchecked")
        public void handle(HttpExchange ctx) throws Exception {
            String sessionId = pathVar(ctx, "id");
            if (sessionId == null || sessionId.isBlank()) throw badRequest("缺少会话 id");

            Map<String, Object> body = ctx.bodyAsJson(Map.class);
            if (body == null) throw badRequest("需要 JSON 请求体");
            String tool = com.jujin.agent.http.support.ApiSupport.strField(body.get("tool"), "tool");
            if (tool == null || tool.isBlank()) throw badRequest("缺少 tool");

            var key = com.jujin.agent.runtime.session.SessionKey.of(
                com.jujin.agent.runtime.identity.RequestContext.require().accountId(), sessionId);
            boolean granted = Boolean.TRUE.equals(body.get("granted"));
            if (granted) grants.grant(key, tool);
            else grants.revoke(key, tool);

            ctx.sendJson(200, new com.jujin.agent.http.dto.SessionViews.ToolGrant(
                sessionId, tool, granted, grants.granted(key)));
        }
    }
}
