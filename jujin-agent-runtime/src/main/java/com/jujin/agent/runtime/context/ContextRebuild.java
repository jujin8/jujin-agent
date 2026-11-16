package com.jujin.agent.runtime.context;

import com.jujin.agent.runtime.core.AgentMessage;
import com.jujin.agent.runtime.event.EventProtocol;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 上下文压缩失败后的**恢复状态机 + 有界交接**。
 *
 * <h2>为什么需要它</h2>
 * {@link ContextCompressor} 是确定性的：压不下去时 {@code AgentLoop} 以
 * {@code CONTEXT_OVERFLOW} 结束。旧行为下一次发送仍从同一份历史重建，
 * 于是同一面墙会被反复撞；而直接把全部历史再发一遍，既浪费预算，也会把旧工具正文
 * 重新变成"当前观察"。本类只做两件事：把恢复状态写进事件流、把下一次请求裁成有界交接。
 *
 * <h2>状态只描述上下文</h2>
 * 与 {@code SessionStore.TurnState}（IDLE/RUNNING/AWAITING_USER）分开：一个是
 * "这轮在不在跑"，一个是"这份上下文还能不能继续用"。混在一起后，UI 无法同时表达
 * "正在跑，但上下文正在重建"。
 */
public final class ContextRebuild {

    /** 连续失败上限：达到后不再自动重建，必须显式开新会话。 */
    public static final int MAX_ATTEMPTS = 3;

    /** 交接总预算（字符）。比跨轮历史预算小得多，给本轮工具结果留位置。 */
    public static final int HANDOFF_MAX_CHARS = 12_000;

    /** 交接最多保留最近几条 user/assistant。 */
    public static final int HANDOFF_RECENT_MESSAGES = 4;

    private ContextRebuild() { }

    /** 状态名与事件里的字符串一一对应。 */
    public enum State {
        HEALTHY, REQUIRED, REBUILDING, COMPLETED, FAILED;

        public String wire() {
            return name().toLowerCase(Locale.ROOT);
        }
    }

    /**
     * 当前恢复状态。
     *
     * @param attempt      已经开始的第几次重建（首次 required 为 0）
     * @param failures     连续失败次数
     * @param beforeChars 触发溢出/压缩失败时的字符数
     * @param afterChars  压缩后的字符数
     * @param handoffChars 本次实际交给模型的交接字符数
     * @param exhausted   失败次数已达上限，后续不再自动重建
     */
    public record Status(State state, String reason, int attempt, int failures,
                         int beforeChars, int afterChars, int handoffChars,
                         boolean exhausted) {

        public Status {
            state = state == null ? State.HEALTHY : state;
            attempt = Math.max(0, attempt);
            failures = Math.max(0, failures);
            beforeChars = Math.max(0, beforeChars);
            afterChars = Math.max(0, afterChars);
            handoffChars = Math.max(0, handoffChars);
            exhausted = exhausted || failures >= MAX_ATTEMPTS;
        }

        public static Status healthy() {
            return new Status(State.HEALTHY, null, 0, 0, 0, 0, 0, false);
        }

        /** 下一次发送是否需要先做有界交接。 */
        public boolean needsRebuild() {
            return switch (state) {
                case REQUIRED -> true;
                case REBUILDING -> !blocked();
                case FAILED -> !blocked();
                default -> false;
            };
        }

        /** 自动重建已耗尽（或正在重建且次数已用完）。 */
        public boolean blocked() {
            // FAILED 才是终态；REBUILDING 是“已经开始但还没收尾”，必须让它跑完
            // （否则第三次尝试刚启动就会被自己挡住，实际上只跑两次）。
            return state == State.FAILED && (exhausted || failures >= MAX_ATTEMPTS);
        }

        /** 从 required/failed 进入下一次重建。 */
        public Status starting(int handoff) {
            int next = attempt + 1;
            return new Status(State.REBUILDING,
                reason == null || reason.isBlank() ? "overflow" : reason,
                next, failures, beforeChars, afterChars, handoff,
                failures >= MAX_ATTEMPTS);
        }

        /** 本次重建成功：上下文已可继续使用。 */
        public Status completed(int before, int after) {
            return new Status(State.COMPLETED, null, attempt, 0,
                before, after, handoffChars, false);
        }

        /** 本次重建失败：失败次数加一，达到上限后置 exhausted。 */
        public Status failed(String why, int before, int after) {
            int nextFailures = failures + 1;
            return new Status(State.FAILED,
                why == null || why.isBlank() ? reason : why,
                attempt, nextFailures, before, after, handoffChars,
                nextFailures >= MAX_ATTEMPTS);
        }

        /** 第一次压缩后仍超预算（尚未尝试重建）。 */
        public static Status required(int before, int after) {
            return new Status(State.REQUIRED, "overflow", 0, 0,
                before, after, 0, false);
        }

        /** 第一次压缩就失败（不是“压完仍超”）。 */
        public static Status compactFailed(int before, int after) {
            return new Status(State.FAILED, "compact-error", 0, 1,
                before, after, 0, false);
        }
    }

    /**
     * 从事件流读取最新状态。事件流是唯一真相，不新增会话元数据表。
     *
     * <p>只认 {@code context_rebuild}；未知/缺字段的老事件按 HEALTHY 处理。
     */
    public static Status status(List<EventProtocol.Envelope> events) {
        Status status = Status.healthy();
        if (events == null) return status;
        for (var e : events) {
            if (e == null || !"context_rebuild".equals(e.type())) continue;
            var d = e.data();
            if (d == null) continue;
            State state = parseState(d.get("state"));
            status = new Status(state, string(d.get("reason")),
                integer(d.get("attempt")), integer(d.get("failures")),
                integer(d.get("beforeChars")), integer(d.get("afterChars")),
                integer(d.get("handoffChars")), bool(d.get("exhausted")));
        }
        return status;
    }

    /** 状态事件载荷（字段名是持久化契约，客户端/监控按它读）。 */
    public static Map<String, Object> data(Status status) {
        var d = new LinkedHashMap<String, Object>();
        d.put("state", status.state().wire());
        if (status.reason() != null && !status.reason().isBlank()) {
            d.put("reason", status.reason());
        }
        d.put("attempt", status.attempt());
        d.put("failures", status.failures());
        d.put("beforeChars", status.beforeChars());
        d.put("afterChars", status.afterChars());
        if (status.handoffChars() > 0) d.put("handoffChars", status.handoffChars());
        if (status.exhausted()) d.put("exhausted", true);
        return Map.copyOf(d);
    }

    /**
     * 把完整历史裁成**有界交接**：
     * 已有摘要 + 最近几条 user/assistant + 被丢内容里的关键数字，总长不超过
     * {@link #HANDOFF_MAX_CHARS}。
     *
     * <p>刻意不接收 TOOL 消息：跨轮历史本来就不回放工具原文；即使调用方误传，
     * 这里也会跳过，避免把旧工具结果重新变成当前证据。
     */
    public static List<AgentMessage> boundedHandoff(List<AgentMessage> source) {
        if (source == null || source.isEmpty()) return List.of();

        String digest = null;
        var rest = new ArrayList<AgentMessage>();
        for (var m : source) {
            if (m == null) continue;
            String text = m.text() == null ? "" : m.text();
            if (m.role() == AgentMessage.Role.ASSISTANT
                && text.startsWith(ContextDigest.PREFIX)) {
                digest = text.substring(ContextDigest.PREFIX.length()).strip();
                continue;
            }
            if (m.role() == AgentMessage.Role.USER || m.role() == AgentMessage.Role.ASSISTANT) {
                rest.add(m);
            }
        }

        int from = Math.max(0, rest.size() - HANDOFF_RECENT_MESSAGES);
        // 不要从一条孤立的 assistant 开始：那样模型会以为上半句被吞了。
        while (from > 0 && from < rest.size()
            && rest.get(from).role() == AgentMessage.Role.ASSISTANT
            && rest.get(from - 1).role() == AgentMessage.Role.USER) {
            from--;
        }
        var recent = new ArrayList<>(rest.subList(from, rest.size()));
        String facts = KeyFacts.extract(join(rest.subList(0, from)), KeyFacts.MAX_ITEMS);

        var note = new StringBuilder(ContextDigest.PREFIX)
            .append("（上下文已重建：旧工具原文未重放");
        if (digest != null && !digest.isBlank()) {
            note.append("；已有摘要：").append(digest);
        }
        if (!facts.isBlank()) {
            note.append("；旧对话关键数字：").append(facts);
        }
        note.append("）");

        String head = note.length() <= HANDOFF_MAX_CHARS
            ? note.toString() : clip(note.toString(), HANDOFF_MAX_CHARS);
        var out = new ArrayList<AgentMessage>();
        out.add(AgentMessage.assistant(head));

        int remaining = HANDOFF_MAX_CHARS - head.length() - 1;
        for (int i = recent.size() - 1; i >= 0 && remaining > 80; i--) {
            var m = recent.get(i);
            String text = m.text() == null ? "" : m.text();
            if (text.isBlank()) continue;
            String textToUse = text.length() <= remaining - 1
                ? text : clip(text, Math.max(1, remaining - 1));
            remaining -= textToUse.length();
            var kept = m.role() == AgentMessage.Role.USER
                ? AgentMessage.user(textToUse) : AgentMessage.assistant(textToUse);
            out.add(1, kept);                 // 逆序取，插到摘要后保持时间顺序
        }
        return List.copyOf(out);
    }

    /** 一组消息的字符数（与压缩器同一口径）。 */
    public static int chars(List<AgentMessage> messages) {
        return ContextCompressor.totalChars(messages);
    }

    private static String join(List<AgentMessage> messages) {
        var sb = new StringBuilder();
        for (var m : messages) {
            if (m != null && m.text() != null) sb.append(m.text()).append('\n');
        }
        return sb.toString();
    }

    private static String clip(String text, int max) {
        if (text.length() <= max) return text;
        if (max <= 1) return text.substring(0, max);
        return text.substring(0, max - 1) + "…";
    }

    private static State parseState(Object raw) {
        if (raw == null) return State.HEALTHY;
        String s = String.valueOf(raw).strip().toUpperCase(Locale.ROOT);
        try {
            return State.valueOf(s);
        } catch (IllegalArgumentException e) {
            return State.HEALTHY;
        }
    }

    private static String string(Object value) {
        return value == null ? null : String.valueOf(value);
    }

    private static int integer(Object value) {
        if (value == null) return 0;
        try {
            return Integer.parseInt(String.valueOf(value));
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private static boolean bool(Object value) {
        return value instanceof Boolean b ? b : Boolean.parseBoolean(String.valueOf(value));
    }
}
