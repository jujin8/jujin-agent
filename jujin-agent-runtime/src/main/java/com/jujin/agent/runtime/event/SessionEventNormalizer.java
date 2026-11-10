package com.jujin.agent.runtime.event;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

/**
 * 会话事件流的**不变量检查** —— 纯函数，不写盘、不改行为。
 *
 * <h2>为什么需要</h2>
 * 事件流是"客户端状态机"的唯一输入。流一旦不自洽，客户端不是报错而是**挂住**：
 * <ul>
 *   <li>{@code tool_started} 没有对应的 {@code tool_finished} → 界面永远显示"正在调用 X"</li>
 *   <li>一轮里两个 {@code finished} → 客户端按第一个收摊，后面的正文全丢</li>
 *   <li>{@code model_delta} 落在轮外 → 增量拼到上一轮的答案后面</li>
 * </ul>
 * 这些都不是理论风险：一次异常路径漏发 {@code tool_finished} 就够了，而**没有任何东西会报错**。
 *
 * <p>本类把这些变成**可断言的清单**：测试跑真实一轮后要求零违规；排查线上会话时
 * 也可以对历史事件跑一遍（{@code SessionStore#violations}）。
 *
 * <h2>它不是什么</h2>
 * 不是写入路径上的拦截器 —— 每条事件都全量扫一遍是 O(n²)。它只回答
 * "这条流自不自洽"，什么时候问由调用方决定。
 */
public final class SessionEventNormalizer {

    private SessionEventNormalizer() { }

    /**
     * 一条违规。
     *
     * @param seq  出问题的事件序号（能定位到具体那一条）
     * @param kind 违规种类（稳定标识，便于测试断言与日志聚合）
     * @param detail 人读的说明
     */
    public record Violation(long seq, Kind kind, String detail) {
        @Override
        public String toString() {
            return "seq=" + seq + " " + kind + ": " + detail;
        }
    }

    public enum Kind {
        /** 同一轮里出现了第二个 finished。 */
        DUPLICATE_FINISHED,
        /** 一轮开了却没收到 finished（客户端按 finished 收摊 → 永远等下去）。 */
        MISSING_FINISHED,
        /** 工具开了没关（客户端会一直显示"正在调用"）。 */
        UNCLOSED_TOOL_CALL,
        /** 关闭了一个从未开始过的工具调用。 */
        ORPHAN_TOOL_FINISHED,
        /** 正文增量落在轮外（会拼到上一轮的答案里）。 */
        DELTA_OUTSIDE_TURN,
        /** 序号不递增（客户端据 seq 判断缺口，乱序等于永远对不上）。 */
        NON_MONOTONIC_SEQ
    }

    /** 扫一遍事件流，返回全部违规（空 = 自洽）。 */
    public static List<Violation> scan(List<EventProtocol.Envelope> events) {
        var out = new ArrayList<Violation>();
        if (events == null || events.isEmpty()) return out;

        boolean inTurn = false;
        boolean finishedThisTurn = false;
        // 本轮有没有开过 Agent 循环（turn_started），以及第一条在哪个 seq
        boolean sawTurnStarted = false;
        long turnStartedSeq = -1;
        // 状态已经收到终态、但还没等到 finished 的那一轮 —— **不立刻报**：
        // 正常顺序是 finished 在前、turn_state 在后，但流本身不保证，
        // 所以挂起等一句 finished；等到下一轮开始或流结束还没有，才算漏发。
        long pendingMissing = -1;
        long lastSeq = Long.MIN_VALUE;
        // toolCallId → 开始事件的 seq（用于报"哪次调用没收尾"）
        var openTools = new LinkedHashMap<String, Long>();

        for (EventProtocol.Envelope e : events) {
            if (e.seq() <= lastSeq) {
                out.add(new Violation(e.seq(), Kind.NON_MONOTONIC_SEQ,
                    "序号未递增（上一条 " + lastSeq + "）"));
            }
            lastSeq = e.seq();

            var type = SessionEventType.parse(e.type());
            if (type == null) continue;   // 进度类事件：开放集合，不参与不变量

            switch (type) {
                case TURN_STARTED -> {
                    // 上一轮若还有没关的工具，先记在上一轮名下再开新轮
                    drainOpenTools(openTools, out);
                    if (pendingMissing > 0) {
                        out.add(missingFinished(pendingMissing));
                        pendingMissing = -1;
                    }
                    inTurn = true;
                    finishedThisTurn = false;
                    if (!sawTurnStarted) {
                        sawTurnStarted = true;
                        turnStartedSeq = e.seq();
                    }
                }
                case FINISHED -> {
                    if (finishedThisTurn) {
                        out.add(new Violation(e.seq(), Kind.DUPLICATE_FINISHED,
                            "同一轮出现第二个 finished —— 客户端会按第一个收摊"));
                    }
                    finishedThisTurn = true;
                    sawTurnStarted = false;
                    pendingMissing = -1;   // 迟到的 finished 也算数：这一轮收到了
                    inTurn = false;
                    drainOpenTools(openTools, out);
                }
                case TOOL_STARTED -> openTools.put(toolCallId(e), e.seq());
                case TOOL_FINISHED -> {
                    String id = toolCallId(e);
                    if (openTools.remove(id) == null) {
                        out.add(new Violation(e.seq(), Kind.ORPHAN_TOOL_FINISHED,
                            "关闭了从未开始的工具调用 " + id));
                    }
                }
                case MODEL_DELTA -> {
                    if (!inTurn) {
                        out.add(new Violation(e.seq(), Kind.DELTA_OUTSIDE_TURN,
                            "正文增量落在轮外 —— 会被拼到上一轮的答案里"));
                    }
                }
                case TURN_STATE -> {
                    // 轮的边界以 turn_state 为准，而不是只看 turn_started：
                    // TurnRunner 一开始就写 RUNNING（那时 AgentLoop 还没发 turn_started），
                    // 只认后者会把正常流误判成"增量落在轮外"。
                    String state = String.valueOf(
                        e.data() == null ? "" : e.data().getOrDefault("state", ""));
                    if ("RUNNING".equalsIgnoreCase(state)) {
                        if (pendingMissing > 0) {
                            // 上一轮的状态早收了，finished 却一直没来 —— 新一轮开始了才敢定性
                            out.add(missingFinished(pendingMissing));
                            pendingMissing = -1;
                        }
                        inTurn = true;
                    } else if (!state.isBlank()) {
                        // 一轮收了口（IDLE / AWAITING_USER / FAILED）却还没见到 finished
                        if (sawTurnStarted) {
                            pendingMissing = turnStartedSeq;
                            sawTurnStarted = false;
                        }
                        inTurn = false;
                        finishedThisTurn = false;
                        drainOpenTools(openTools, out);
                    }
                }
                default -> { /* MESSAGE / MODEL_RESPONDED：离散信息点 */ }
            }
        }
        drainOpenTools(openTools, out);
        // 流在轮中截断（进程被杀 / 文件只写了一半），或最后一轮真的漏了 finished
        if (sawTurnStarted) {
            out.add(missingFinished(turnStartedSeq));
        } else if (pendingMissing > 0) {
            out.add(missingFinished(pendingMissing));
        }
        return out;
    }

    private static Violation missingFinished(long seq) {
        return new Violation(seq, Kind.MISSING_FINISHED,
            "第 " + seq + " 条开了轮（turn_started）却始终没有 finished —— "
                + "按 finished 收摊的客户端会一直等下去");
    }

    private static void drainOpenTools(Map<String, Long> open, List<Violation> out) {
        if (open.isEmpty()) return;
        for (var entry : new LinkedHashSet<>(open.entrySet())) {
            out.add(new Violation(entry.getValue(), Kind.UNCLOSED_TOOL_CALL,
                "工具调用 " + entry.getKey() + " 没有对应的 tool_finished"));
        }
        open.clear();
    }

    private static String toolCallId(EventProtocol.Envelope e) {
        Object id = e.data() == null ? null : e.data().get("toolCallId");
        return id == null ? "" : String.valueOf(id);
    }
}
