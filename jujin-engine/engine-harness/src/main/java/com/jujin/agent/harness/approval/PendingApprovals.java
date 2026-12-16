package com.jujin.agent.harness.approval;

import com.jujin.agent.harness.session.SessionHub;
import com.jujin.agent.runtime.event.EventProtocol;
import com.jujin.agent.runtime.event.SessionEventType;
import com.jujin.agent.runtime.loop.AgentLoop;
import com.jujin.agent.session.SessionRecorder;
import com.jujin.agent.session.SessionStorePort;
import com.jujin.freeway.ioc.annotation.Inject;
import com.jujin.freeway.ioc.annotation.Symbol;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * HITL 待审批投影：**一批** tool calls 的暂停/决策/resume 状态。
 *
 * <p>事件流是唯一真相。暂停发生在任何工具执行之前；因此恢复时只需把
 * assistant(tool_calls) 和用户决策结果接回，不需要重放此前已执行的工具。
 * 这与“授权记忆”不同：授权回答的是“这个工具以后还问不问”，本类回答
 * “这一次调用批不批”。
 */
public final class PendingApprovals {

    public enum Status { PENDING, EXPIRED, RESUMED }
    public enum Outcome { OK, NOT_FOUND, CONFLICT, EXPIRED }

    /** 一次待审批调用；decision 是暂停时的 gate 判定。 */
    public record Call(String callId, String toolName, Map<String, Object> args,
                       String decision) {
        public Call {
            args = args == null ? Map.of() : Map.copyOf(args);
            decision = decision == null ? "ASK" : decision;
        }

        public boolean asksUser() {
            return "ASK".equalsIgnoreCase(decision);
        }

        public Map<String, Object> toMap() {
            var m = new LinkedHashMap<String, Object>();
            m.put("callId", callId);
            m.put("tool", toolName);
            m.put("args", args);
            m.put("decision", decision);
            return Map.copyOf(m);
        }
    }

    /** 当前批次的只读投影。 */
    public record Snapshot(String approvalId, String sessionId, String assistantText,
                           List<Call> calls, Map<String, Boolean> decisions,
                           Status status, long createdAt, long expiresAt) {
        public Snapshot {
            calls = calls == null ? List.of() : List.copyOf(calls);
            decisions = decisions == null ? Map.of() : Map.copyOf(decisions);
            status = status == null ? Status.PENDING : status;
            assistantText = assistantText == null ? "" : assistantText;
        }

        public boolean pending() {
            return status == Status.PENDING;
        }

        public List<Call> askCalls() {
            return calls.stream().filter(Call::asksUser).toList();
        }

        public boolean allDecided() {
            var ask = askCalls();
            return !ask.isEmpty() && ask.stream().allMatch(c -> decisions.containsKey(c.callId()));
        }

        public Map<String, Boolean> decisionMap() {
            return Map.copyOf(decisions);
        }

        public Map<String, Object> toMap() {
            var m = new LinkedHashMap<String, Object>();
            m.put("approvalId", approvalId);
            m.put("sessionId", sessionId);
            m.put("assistantText", assistantText);
            m.put("calls", calls.stream().map(Call::toMap).toList());
            m.put("decisions", decisions);
            m.put("status", status.name().toLowerCase(java.util.Locale.ROOT));
            m.put("createdAt", createdAt);
            m.put("expiresAt", expiresAt);
            m.put("allDecided", allDecided());
            return Map.copyOf(m);
        }
    }

    public record Change(Outcome outcome, Snapshot snapshot) {
        public boolean ok() {
            return outcome == Outcome.OK;
        }
    }

    private final SessionStorePort store;
    private final SessionHub hub;
    private final long ttlMs;

    public PendingApprovals(SessionStorePort store, SessionHub hub) {
        this(store, hub, 600_000);
    }

    @Inject
    public PendingApprovals(SessionStorePort store, SessionHub hub,
                            @Symbol("${agent.turn.approval-ttl-ms:600000}") long ttlMs) {
        this.store = store;
        this.hub = hub;
        this.ttlMs = Math.max(1_000, ttlMs);
    }

    /** 当前最新批次（含已决策/已过期/已恢复）。 */
    public Optional<Snapshot> current(String accountId, String sessionId) {
        Snapshot latest = null;
        var byId = new LinkedHashMap<String, Snapshot>();
        for (var e : store.visibleEvents(accountId, sessionId)) {
            if (e == null || e.data() == null) continue;
            var d = e.data();
            switch (e.type()) {
                case "approval_requested" -> {
                    String id = str(d.get("approvalId"));
                    if (id.isBlank()) continue;
                    var calls = calls(d.get("calls"));
                    long created = e.at();
                    var s = new Snapshot(id, sessionId, str(d.get("assistantText")),
                        calls, Map.of(), Status.PENDING, created, created + ttlMs);
                    byId.put(id, s);
                    latest = s;
                }
                case "approval_decided" -> {
                    String id = str(d.get("approvalId"));
                    String callId = str(d.get("callId"));
                    var s = byId.get(id);
                    if (s == null || callId.isBlank()) continue;
                    var decisions = new LinkedHashMap<>(s.decisions());
                    decisions.put(callId, bool(d.get("granted")));
                    var next = new Snapshot(s.approvalId(), s.sessionId(), s.assistantText(),
                        s.calls(), decisions, s.status(), s.createdAt(), s.expiresAt());
                    byId.put(id, next);
                    if (id.equals(latest == null ? null : latest.approvalId())) latest = next;
                }
                case "approval_expired" -> {
                    String id = str(d.get("approvalId"));
                    var s = byId.get(id);
                    if (s == null) continue;
                    var next = new Snapshot(s.approvalId(), s.sessionId(), s.assistantText(),
                        s.calls(), s.decisions(), Status.EXPIRED, s.createdAt(), s.expiresAt());
                    byId.put(id, next);
                    if (id.equals(latest == null ? null : latest.approvalId())) latest = next;
                }
                case "approval_resumed" -> {
                    String id = str(d.get("approvalId"));
                    var s = byId.get(id);
                    if (s == null) continue;
                    var next = new Snapshot(s.approvalId(), s.sessionId(), s.assistantText(),
                        s.calls(), s.decisions(), Status.RESUMED, s.createdAt(), s.expiresAt());
                    byId.put(id, next);
                    if (id.equals(latest == null ? null : latest.approvalId())) latest = next;
                }
                default -> { }
            }
        }
        return Optional.ofNullable(latest);
    }

    /** 当前仍可决策的批次；已过期返回空（同时可显式写 expired）。 */
    public Optional<Snapshot> pending(String accountId, String sessionId) {
        return current(accountId, sessionId)
            .filter(s -> s.status() == Status.PENDING && s.expiresAt() > System.currentTimeMillis());
    }

    /**
     * 写入一个决策。已用同一决定重复调用幂等；换决定返回 CONFLICT。
     * 不做 resume —— 是否 resume 由调用方在 allDecided 后决定。
     */
    public synchronized Change decide(String accountId, String sessionId, String approvalId,
                                      String callId, boolean granted) {
        var found = current(accountId, sessionId);
        if (found.isEmpty()) return new Change(Outcome.NOT_FOUND, null);
        var s = found.get();
        if (!s.approvalId().equals(approvalId)) return new Change(Outcome.NOT_FOUND, s);
        if (s.status() == Status.EXPIRED) return new Change(Outcome.EXPIRED, s);
        if (s.status() == Status.RESUMED) return new Change(Outcome.CONFLICT, s);
        if (s.expiresAt() <= System.currentTimeMillis()) {
            append(accountId, sessionId, SessionEventType.APPROVAL_EXPIRED,
                Map.of("approvalId", approvalId, "reason", "TTL"));
            return new Change(Outcome.EXPIRED, s);
        }
        var call = s.calls().stream().filter(c -> c.callId().equals(callId)).findFirst();
        if (call.isEmpty() || !call.get().asksUser()) return new Change(Outcome.NOT_FOUND, s);
        Boolean previous = s.decisions().get(callId);
        if (previous != null) {
            return new Change(previous == granted ? Outcome.OK : Outcome.CONFLICT, s);
        }
        append(accountId, sessionId, SessionEventType.APPROVAL_DECIDED,
            Map.of("approvalId", approvalId, "callId", callId, "granted", granted));
        return new Change(Outcome.OK, current(accountId, sessionId).orElse(s));
    }

    /** resume 成功后标记；之后再决策返回 CONFLICT，避免把已恢复批次当新卡。 */
    public synchronized void markResumed(String accountId, String sessionId, String approvalId) {
        append(accountId, sessionId, SessionEventType.APPROVAL_RESUMED,
            Map.of("approvalId", approvalId));
    }

    public synchronized void expire(String accountId, String sessionId, String approvalId,
                                    String reason) {
        append(accountId, sessionId, SessionEventType.APPROVAL_EXPIRED,
            Map.of("approvalId", approvalId, "reason", reason == null ? "EXPIRED" : reason));
    }

    private void append(String accountId, String sessionId, SessionEventType type,
                        Map<String, Object> data) {
        // 审批状态变更必须落盘成功才算数（progress 会吞异常，导致 resumed 未持久化仍返回成功）。
        store.appendNext(accountId, sessionId,
            s -> new EventProtocol.Envelope(EventProtocol.VERSION, s, type.type(),
                System.currentTimeMillis(), data),
            e -> { if (hub != null) hub.publish(accountId, sessionId, e); });
    }

    private static List<Call> calls(Object raw) {
        if (!(raw instanceof List<?> list)) return List.of();
        var out = new ArrayList<Call>();
        for (Object o : list) {
            if (!(o instanceof Map<?, ?> m)) continue;
            String id = str(m.get("callId"));
            String tool = str(m.get("tool"));
            if (id.isBlank() || tool.isBlank()) continue;
            out.add(new Call(id, tool, map(m.get("args")), str(m.get("decision"))));
        }
        return List.copyOf(out);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> map(Object raw) {
        if (raw instanceof Map<?, ?> m) {
            var out = new LinkedHashMap<String, Object>();
            m.forEach((k, v) -> out.put(String.valueOf(k), v));
            return out;
        }
        return Map.of();
    }

    private static String str(Object v) {
        return v == null ? "" : String.valueOf(v);
    }

    private static boolean bool(Object v) {
        return v instanceof Boolean b ? b : Boolean.parseBoolean(String.valueOf(v));
    }

    /** 由 runtime 的 pending 转成事件使用的 call maps。 */
    public static List<Map<String, Object>> callMaps(List<AgentLoop.PendingToolCall> calls) {
        if (calls == null) return List.of();
        var out = new ArrayList<Map<String, Object>>();
        for (var c : calls) {
            var m = new LinkedHashMap<String, Object>();
            m.put("callId", c.callId());
            m.put("tool", c.toolName());
            m.put("args", c.args() == null ? Map.of() : c.args());
            m.put("decision", c.decision() == null ? "ALLOW" : c.decision().name());
            out.add(Map.copyOf(m));
        }
        return List.copyOf(out);
    }
}
