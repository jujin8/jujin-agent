package com.jujin.agent.harness.loop;

import com.jujin.agent.harness.approval.PendingApprovals;
import com.jujin.agent.runtime.event.SessionEventType;
import com.jujin.agent.runtime.loop.AgentLoop;
import com.jujin.agent.runtime.tool.AbilityContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Map;

/**
 * 一轮产生的"旁路事件" —— HITL 暂停、上下文重建状态、过期证据告警。
 *
 * <p>从 {@link TurnExecution} 抽出。这些事件的共同点：<b>失败不能让这一轮失败</b>，
 * 但漏掉会让界面/下一轮做错决定（比如没写 {@code required} 就不会重建上下文）。
 * 放在一处，容错口径只需要统一一次。
 */
final class TurnEvents {

    private static final Logger LOG = LoggerFactory.getLogger(TurnEvents.class);

    private TurnEvents() {}

    /** HITL 暂停事件；恢复时由 PendingApprovals 折叠。 */
    static void recordApprovalRequest(TurnRunner.Context ctx, AgentLoop.Outcome outcome,
                                      AbilityContext.EventSink events, String assistantText) {
        if (ctx == null || events == null || outcome.pendingCalls().isEmpty()) return;
        var data = new java.util.LinkedHashMap<String, Object>();
        data.put("approvalId", "a_" + java.util.UUID.randomUUID().toString().replace("-", ""));
        data.put("assistantText", assistantText == null ? "" : assistantText);
        data.put("calls", PendingApprovals.callMaps(outcome.pendingCalls()));
        data.put("turn", outcome.turns());
        events.accept(SessionEventType.APPROVAL_REQUESTED.type(), data);
    }

    /**
     * 把本轮上下文失败/恢复结果写进会话事件流。
     *
     * <p>状态只描述上下文能否继续用，不改 {@code TurnState}。首次溢出写
     * {@code required}；重建轮成功写 {@code completed}，再次溢出/压缩器报错写
     * {@code failed}。TurnRunner 下一次发送会按最新状态决定是否做有界交接。
     */
    static void recordContextRebuild(TurnRunner.Context ctx, AgentLoop.Outcome outcome,
                                     AbilityContext.EventSink events) {
        if (ctx == null || events == null) return;
        var current = ctx.rebuildStatus();
        boolean overflow = outcome.stop() == com.jujin.agent.runtime.core.StopReason.CONTEXT_OVERFLOW;
        boolean compactError = outcome.stop() == com.jujin.agent.runtime.core.StopReason.COMPACT_ERROR;
        int before = outcome.contextBefore();
        int after = outcome.contextAfter();
        if (after <= 0) after = com.jujin.agent.runtime.context.ContextCompressor
            .totalChars(outcome.transcript());
        if (before <= 0) before = after;

        if (!overflow && !compactError) {
            if (ctx.rebuilding()) {
                emitRebuild(events, current.completed(before, after));
            }
            return;
        }
        String reason = overflow ? "overflow" : "compact-error";
        if (ctx.rebuilding()) {
            emitRebuild(events, current.failed(reason, before, after));
        } else if (overflow) {
            emitRebuild(events, com.jujin.agent.runtime.context.ContextRebuild.Status
                .required(before, after));
        } else {
            emitRebuild(events, com.jujin.agent.runtime.context.ContextRebuild.Status
                .compactFailed(before, after));
        }
    }

    private static void emitRebuild(AbilityContext.EventSink events,
                                    com.jujin.agent.runtime.context.ContextRebuild.Status status) {
        events.accept(SessionEventType.CONTEXT_REBUILD.type(),
            com.jujin.agent.runtime.context.ContextRebuild.data(status));
    }

    /** 证据账本事件（跨轮 E# 连续：即使本轮失败，已分配的编号也不能复用）。 */
    static void recordEvidence(TurnRunner.Context ctx,
                               com.jujin.agent.runtime.evidence.EvidenceLedger ledger) {
        if (ctx == null || ledger.entries().isEmpty()) return;
        var entries = new java.util.ArrayList<Map<String, Object>>();
        for (var e : ledger.entries()) {
            var m = new java.util.LinkedHashMap<String, Object>();
            m.put("id", e.id());
            m.put("uri", e.uri());
            m.put("title", e.title());
            if (!e.siteName().isBlank()) m.put("siteName", e.siteName());
            if (e.dated() != null) m.put("publishedAt", e.dated().toString());
            if (!e.summary().isBlank()) m.put("summary", e.summary());
            entries.add(m);
        }
        try {
            ctx.events().accept("evidence", Map.of(
                "maxSeq", ledger.lastSeq(), "entries", entries));
        } catch (RuntimeException e) {
            LOG.debug("[agent-turn] 证据账本事件写入失败（不影响本轮）: {}", e.getMessage());
        }
    }
}
