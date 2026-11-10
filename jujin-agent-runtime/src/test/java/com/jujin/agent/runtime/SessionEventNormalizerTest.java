package com.jujin.agent.runtime;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import com.jujin.agent.runtime.event.EventProtocol;
import com.jujin.agent.runtime.event.SessionEventNormalizer;
import com.jujin.agent.runtime.event.SessionEventType;
import com.jujin.agent.runtime.event.EventGroup;

/**
 * 事件流不变量 —— 流一旦不自洽，客户端不是报错而是**挂住**。
 *
 * <p>这里逐条制造"坏流"，确认能被指出来（并指明序号）。真实流程自洽性由
 * `TurnRunnerEventFlowTest` 用真跑一轮来保证。
 */
class SessionEventNormalizerTest {

    private static EventProtocol.Envelope env(long seq, String type, Map<String, Object> data) {
        return new EventProtocol.Envelope(EventProtocol.VERSION, seq, type, seq, data);
    }

    private static EventProtocol.Envelope toolStart(long seq, String id) {
        return env(seq, SessionEventType.TOOL_STARTED.type(), Map.of("toolCallId", id));
    }

    private static EventProtocol.Envelope toolEnd(long seq, String id) {
        return env(seq, SessionEventType.TOOL_FINISHED.type(), Map.of("toolCallId", id));
    }

    private static EventProtocol.Envelope turnStart(long seq) {
        return env(seq, SessionEventType.TURN_STARTED.type(), Map.of("turn", 1));
    }

    private static EventProtocol.Envelope finished(long seq) {
        return env(seq, SessionEventType.FINISHED.type(), Map.of("reason", "MODEL_DONE"));
    }

    private static List<SessionEventNormalizer.Kind> kinds(List<EventProtocol.Envelope> events) {
        return SessionEventNormalizer.scan(events).stream()
            .map(SessionEventNormalizer.Violation::kind).toList();
    }

    @Test
    void wellFormedStreamHasNoViolations() {
        var events = List.of(
            turnStart(1),
            toolStart(2, "c1"), toolEnd(3, "c1"),
            env(4, SessionEventType.MODEL_DELTA.type(), Map.of("text", "答")),
            env(5, SessionEventType.TURN_STATE.type(), Map.of("state", "IDLE")),
            finished(6));

        assertTrue(SessionEventNormalizer.scan(events).isEmpty(),
            "自洽的流不该报违规: " + SessionEventNormalizer.scan(events));
    }

    @Test
    void unclosedToolCallIsReportedAtItsStartSeq() {
        var events = List.of(turnStart(1), toolStart(2, "c9"), finished(3));

        var violations = SessionEventNormalizer.scan(events);
        assertEquals(1, violations.size(), violations.toString());
        assertEquals(SessionEventNormalizer.Kind.UNCLOSED_TOOL_CALL, violations.get(0).kind());
        assertEquals(2, violations.get(0).seq(), "要指出是**哪一次**调用没收尾");
    }

    @Test
    void orphanToolFinishedIsReported() {
        var events = List.of(turnStart(1), toolEnd(2, "c9"), finished(3));

        assertEquals(List.of(SessionEventNormalizer.Kind.ORPHAN_TOOL_FINISHED), kinds(events));
    }

    @Test
    void duplicateFinishedIsReported() {
        var events = List.of(turnStart(1), finished(2), finished(3));

        assertEquals(List.of(SessionEventNormalizer.Kind.DUPLICATE_FINISHED), kinds(events));
    }

    @Test
    void deltaOutsideTurnIsReported() {
        var events = List.of(
            turnStart(1), finished(2),
            env(3, SessionEventType.MODEL_DELTA.type(), Map.of("text", "漂在外面")));

        assertEquals(List.of(SessionEventNormalizer.Kind.DELTA_OUTSIDE_TURN), kinds(events));
    }

    @Test
    void nonMonotonicSeqIsReported() {
        var events = List.of(
            env(1, SessionEventType.MESSAGE.type(), Map.of()),
            env(1, SessionEventType.MESSAGE.type(), Map.of()));

        assertEquals(List.of(SessionEventNormalizer.Kind.NON_MONOTONIC_SEQ), kinds(events));
    }

    /** 进度类事件类型名是开放集合：不认识就当进度，不参与不变量。 */
    @Test
    void unknownTypesAreTreatedAsProgress() {
        var events = new ArrayList<EventProtocol.Envelope>();
        events.add(env(1, "diagnosis_node", Map.of("progress", 30)));
        events.add(env(2, "precompute_step", Map.of("done", 5)));

        assertTrue(SessionEventNormalizer.scan(events).isEmpty());
        assertEquals(EventGroup.PROGRESS, EventGroup.of("diagnosis_node"));
        assertFalse(EventGroup.of("diagnosis_node").required());
    }

    /** 分组绑定不能漂：生命周期事件必须不可过滤。 */
    @Test
    void lifecycleGroupIsMarkedRequired() {
        assertTrue(EventGroup.of("finished").required());
        assertTrue(EventGroup.of("turn_state").required());
        assertFalse(EventGroup.of("message").required());
        assertEquals(EventGroup.TOOL, EventGroup.of("tool_started"));
        assertEquals(EventGroup.TEXT, EventGroup.of("model_delta"));
    }

    /** 每轮独立记账：上一轮欠的工具不会算到下一轮头上。 */
    @Test
    void violationsAreScopedPerTurn() {
        var events = List.of(
            turnStart(1), toolStart(2, "c1"), finished(3),      // 第一轮欠一个
            turnStart(4), toolStart(5, "c2"), toolEnd(6, "c2"), finished(7));

        var violations = SessionEventNormalizer.scan(events);
        assertEquals(1, violations.size(), violations.toString());
        assertEquals(2, violations.get(0).seq(), "只该报第一轮那一次");
    }

    // ── finished 恰好一次 ──────────────────────────────────

    /** 开了轮却没收到 finished：按 finished 收摊的客户端会一直等下去。 */
    @Test
    void missingFinishedIsReportedAtTurnStart() {
        var events = List.of(
            turnStart(1),
            env(2, SessionEventType.TURN_STATE.type(), Map.of("state", "IDLE")));

        var violations = SessionEventNormalizer.scan(events);
        assertEquals(1, violations.size(), violations.toString());
        assertEquals(SessionEventNormalizer.Kind.MISSING_FINISHED, violations.get(0).kind());
        assertEquals(1, violations.get(0).seq(), "要能定位到是哪一轮开的头");
    }

    /**
     * 顺序不保证：finished 晚于 turn_state 到也算数。
     *
     * <p>真实流程是 finished 在前，但事件流是两个线程写的（循环与收尾），
     * 卡死顺序会把一次正常收尾误报成漏发。
     */
    @Test
    void finishedArrivingAfterTurnStateStillCounts() {
        var events = List.of(
            turnStart(1),
            env(2, SessionEventType.TURN_STATE.type(), Map.of("state", "IDLE")),
            finished(3));

        assertTrue(SessionEventNormalizer.scan(events).isEmpty(),
            "迟到的 finished 也要认: " + SessionEventNormalizer.scan(events));
    }

    /** 上一轮欠的 finished 要在下一轮开始时算账，不能一直挂着等流结束。 */
    @Test
    void missingFinishedOfEarlierTurnIsReportedWhenNextTurnStarts() {
        var events = List.of(
            turnStart(1),
            env(2, SessionEventType.TURN_STATE.type(), Map.of("state", "IDLE")),
            turnStart(3), finished(4));

        var violations = SessionEventNormalizer.scan(events);
        assertEquals(1, violations.size(), violations.toString());
        assertEquals(SessionEventNormalizer.Kind.MISSING_FINISHED, violations.get(0).kind());
        assertEquals(1, violations.get(0).seq(), "报的是欠账的那一轮");
    }

    /** 没开过循环的轮（NO_TOOLS / NO_MODEL 提前返回）不算漏发 finished —— 它压根没开始。 */
    @Test
    void turnThatNeverStartedTheLoopIsNotMissingFinished() {
        var events = List.of(
            env(1, SessionEventType.TURN_STATE.type(), Map.of("state", "RUNNING")),
            env(2, SessionEventType.MESSAGE.type(), Map.of("role", "user", "text", "你好")),
            env(3, SessionEventType.TURN_STATE.type(), Map.of("state", "FAILED")));

        assertTrue(SessionEventNormalizer.scan(events).isEmpty(),
            "提前返回的轮没有 turn_started，不该报漏发: " + SessionEventNormalizer.scan(events));
    }

    /** 流在轮中截断（进程被杀）也算漏发。 */
    @Test
    void truncatedStreamInTurnIsReported() {
        var events = List.of(turnStart(1), toolStart(2, "c1"), toolEnd(3, "c1"));

        var kinds = kinds(events);
        assertTrue(kinds.contains(SessionEventNormalizer.Kind.MISSING_FINISHED), kinds.toString());
    }
}
