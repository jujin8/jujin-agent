package com.jujin.agent.session;

import com.jujin.agent.runtime.event.EventProtocol;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * 消息级 rewind 的**只读投影**。
 *
 * <p>rewind 不删除事件：它只追加一条 {@code message_rewind} 标记，标记里记录目标轮结束的
 * {@code cutSeq}。读取历史、模型上下文、工具台账时把被截断区间过滤掉，审计/账单/原始事件
 * 仍完整保留。
 *
 * <p>多条标记按时间顺序应用：后一次 rewind 只能继续向前截断，不能把先前已经隐藏的事件
 * 重新“捞回来”。因此这里逐条删除 {@code (cutSeq, markerSeq)}，而不是只认最后一条。
 */
public final class SessionRewind {

    public static final String EVENT_TYPE = "message_rewind";

    private SessionRewind() {}

    /** 一条 rewind 标记。 */
    public record Marker(long markerSeq, long cutSeq, String throughTurnId, int hiddenTurns,
                         long at) { }

    /** 最新一次 rewind 的查询视图（历史 API 用）。 */
    public record State(String throughTurnId, long cutSeq, int hiddenTurns,
                        int hiddenMessages, long at) { }

    /** 可回退的目标轮。{@code cutSeq} 包含目标轮的全部事件（含最后的 turn_state）。 */
    public record Target(String turnId, long cutSeq, int hiddenTurns) { }

    /** 当前事件流里的 rewind 标记（按 seq 升序）。 */
    public static List<Marker> markers(List<EventProtocol.Envelope> events) {
        if (events == null || events.isEmpty()) return List.of();
        var out = new ArrayList<Marker>();
        for (var e : events) {
            if (e == null || !EVENT_TYPE.equals(e.type()) || e.data() == null) continue;
            long cut = longValue(e.data().get("cutSeq"));
            if (cut <= 0) continue;
            out.add(new Marker(e.seq(), cut,
                stringValue(e.data().get("throughTurnId")),
                (int) longValue(e.data().get("hiddenTurns")), e.at()));
        }
        return List.copyOf(out);
    }

    /**
     * 会话的可见事件：原始事件按所有 rewind 标记依次截断。
     *
     * <p>不改变事件顺序、不删除标记本身；标记之后的新事件自然保留。
     */
    public static List<EventProtocol.Envelope> visible(List<EventProtocol.Envelope> events) {
        if (events == null || events.isEmpty()) return List.of();
        var visible = new ArrayList<>(events);
        for (var marker : markers(events)) {
            long cut = marker.cutSeq();
            long at = marker.markerSeq();
            // 标记本身必须保留，否则无法解释“为什么这里截断了”。
            visible.removeIf(e -> e != null && e.seq() > cut && e.seq() < at);
        }
        return List.copyOf(visible);
    }

    /**
     * 找一个可回退的 assistant 轮。
     *
     * <p>只接受**有正文、可用**的 assistant message；失败/中止轮没有可回退的对话锚点。
     * {@code cutSeq} 取该 turnId 的最大 seq（含该轮 turn_state），这样回退后状态仍是
     * 结束态，而不是停在目标轮的 RUNNING。
     */
    public static Optional<Target> findTarget(List<EventProtocol.Envelope> visible, String turnId) {
        if (visible == null || visible.isEmpty() || turnId == null || turnId.isBlank()) {
            return Optional.empty();
        }
        boolean hasAssistant = false;
        long cut = 0;
        for (var e : visible) {
            if (e == null) continue;
            String eventTurn = stringValue(e.data() == null ? null : e.data().get("turnId"));
            if (!turnId.equals(eventTurn)) continue;
            cut = Math.max(cut, e.seq());
            if (isUsableAssistantMessage(e)) hasAssistant = true;
        }
        if (!hasAssistant || cut <= 0) return Optional.empty();

        Set<String> hiddenTurns = new HashSet<>();
        for (var e : visible) {
            if (e == null || e.seq() <= cut) continue;
            if (!isAssistantMessage(e)) continue;
            String hiddenTurn = stringValue(e.data().get("turnId"));
            if (!hiddenTurn.isBlank() && !turnId.equals(hiddenTurn)) hiddenTurns.add(hiddenTurn);
        }
        return Optional.of(new Target(turnId, cut, hiddenTurns.size()));
    }

    /**
     * 最新一次 rewind 的摘要；没有标记返回空。
     *
     * <p>{@code hiddenMessages} 按当前完整事件流计算，能反映多次 rewind 的累计隐藏量。
     */
    public static Optional<State> latest(List<EventProtocol.Envelope> events) {
        var marks = markers(events);
        if (marks.isEmpty()) return Optional.empty();
        var m = marks.get(marks.size() - 1);
        var visibleSeqs = new java.util.HashSet<Long>();
        for (var e : visible(events)) {
            if (e != null) visibleSeqs.add(e.seq());
        }
        int hiddenMessages = 0;
        for (var e : events) {
            if (e == null || !"message".equals(e.type())) continue;
            if (!visibleSeqs.contains(e.seq())) hiddenMessages++;
        }
        return Optional.of(new State(m.throughTurnId(), m.cutSeq(), m.hiddenTurns(),
            hiddenMessages, m.at()));
    }

    /** 目标轮结束的 seq（通常已包含 turn_state IDLE）。 */
    public static Optional<Long> turnCutSeq(List<EventProtocol.Envelope> events, String turnId) {
        if (events == null || turnId == null || turnId.isBlank()) return Optional.empty();
        long cut = 0;
        for (var e : events) {
            if (e == null || e.data() == null) continue;
            if (turnId.equals(stringValue(e.data().get("turnId")))) cut = Math.max(cut, e.seq());
        }
        return cut > 0 ? Optional.of(cut) : Optional.empty();
    }

    private static boolean isAssistantMessage(EventProtocol.Envelope e) {
        return "message".equals(e.type()) && e.data() != null
            && "assistant".equals(stringValue(e.data().get("role")));
    }

    private static boolean isUsableAssistantMessage(EventProtocol.Envelope e) {
        if (!isAssistantMessage(e)) return false;
        String text = stringValue(e.data().get("text"));
        if (text.isBlank()) return false;
        Object usable = e.data().get("usable");
        if (usable instanceof Boolean b && !b) return false;
        if ("false".equalsIgnoreCase(stringValue(usable))) return false;
        String kind = stringValue(e.data().get("kind"));
        return !"ERROR".equals(kind) && !"ABORTED".equals(kind)
            && !"REFUSAL".equals(kind) && !"AWAITING_APPROVAL".equals(kind);
    }

    private static String stringValue(Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    private static long longValue(Object value) {
        if (value instanceof Number n) return n.longValue();
        try {
            return value == null ? 0 : Long.parseLong(String.valueOf(value));
        } catch (NumberFormatException e) {
            return 0;
        }
    }
}
