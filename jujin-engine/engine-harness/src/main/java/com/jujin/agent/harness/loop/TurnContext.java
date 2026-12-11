package com.jujin.agent.harness.loop;

import com.jujin.agent.runtime.ledger.ToolLedger;
import com.jujin.agent.session.SessionRecorder;

/**
 * 传给一轮 body 的上下文实现 —— 从 {@link TurnRunner} 的内嵌类提为顶层。
 *
 * <p>取消状态改为构造时注入的探针：上下文只回答"现在该不该停"，
 * 不需要知道租约存储长什么样。
 */
final class TurnContext implements TurnRunner.Context {

    private static final org.slf4j.Logger LOG =
        org.slf4j.LoggerFactory.getLogger(TurnContext.class);

    private final String accountId;
    private final String sessionId;
    private final String turnId;
    private final SessionRecorder recorder;
    /** 进入本轮时就定下来的历史快照 —— 本轮产生的事件不能在读取中途混进来。 */
    private final java.util.List<com.jujin.agent.runtime.core.AgentMessage> history;
    private final ToolLedger toolLedger;
    private final com.jujin.agent.runtime.context.ContextRebuild.Status rebuildStatus;
    private final boolean rebuilding;
    private final int handoffChars;
    private final java.util.function.BooleanSupplier cancelled;

    TurnContext(String accountId, String sessionId, String turnId, SessionRecorder recorder,
        java.util.List<com.jujin.agent.runtime.core.AgentMessage> history,
        ToolLedger toolLedger,
        com.jujin.agent.runtime.context.ContextRebuild.Status rebuildStatus,
        boolean rebuilding, int handoffChars,
        java.util.function.BooleanSupplier cancelled) {
        this.accountId = accountId;
        this.sessionId = sessionId;
        this.turnId = turnId == null ? "" : turnId;
        this.recorder = recorder;
        this.history = history;
        this.toolLedger = toolLedger == null ? ToolLedger.empty() : toolLedger;
        this.rebuildStatus = rebuildStatus == null
            ? com.jujin.agent.runtime.context.ContextRebuild.Status.healthy() : rebuildStatus;
        this.rebuilding = rebuilding;
        this.handoffChars = Math.max(0, handoffChars);
        this.cancelled = cancelled == null ? () -> false : cancelled;
    }

    @Override public java.util.List<com.jujin.agent.runtime.core.AgentMessage> history() {
        return history;
    }

    @Override public ToolLedger toolLedger() {
        return toolLedger;
    }

    @Override public String evidencePrompt() {
        // 证据卡片只从**本轮开始前**的可见历史渲染：本轮新取用的证据要等下一轮才进系统提示。
        return com.jujin.agent.runtime.evidence.EvidenceLedger
            .promptBlock(recorder.visibleHistory());
    }

    @Override public com.jujin.agent.runtime.context.ContextRebuild.Status rebuildStatus() {
        return rebuildStatus;
    }

    @Override public boolean rebuilding() {
        return rebuilding;
    }

    @Override public int rebuildAttempt() {
        return rebuildStatus.attempt();
    }

    @Override public int rebuildHandoffChars() {
        return handoffChars;
    }

    @Override public String accountId() { return accountId; }

    @Override public String sessionId() { return sessionId; }

    @Override public String turnId() { return turnId; }

    @Override public boolean cancelled() { return cancelled.getAsBoolean(); }

    @Override public int evidenceStartSeq() {
        int max = 0;
        for (var e : recorder.history()) {
            if ("evidence".equals(e.type())) {
                Object maxSeq = e.data().get("maxSeq");
                if (maxSeq != null) {
                    try { max = Math.max(max, Integer.parseInt(String.valueOf(maxSeq))); }
                    catch (NumberFormatException ignored) { }
                }
                continue;
            }
            if (!"message".equals(e.type())) continue;
            for (var c : com.jujin.agent.runtime.core.AgentCitationRegistry
                    .fromMaps(e.data().get("citations"))) {
                var m = java.util.regex.Pattern.compile("E(\\d+)").matcher(c.id());
                if (m.matches()) max = Math.max(max, Integer.parseInt(m.group(1)));
            }
        }
        return max;
    }

    @Override public void log(String message) {
        // 只记 debug：会话事件流是给前端看的，不该被调试文本污染
        LOG.debug("[turn {}] {}", sessionId, message);
    }

    @Override public com.jujin.agent.runtime.tool.AbilityContext.EventSink events() {
        // 进度事件走**既有的会话通道**（写盘 + 广播），不新开一条流：
        // 一条流意味着断线续传、回放、埋点全都复用，不需要第二套。
        return (type, data) -> recorder.progress(type, data);
    }
}
