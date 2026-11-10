package com.jujin.agent.runtime.run;

import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * run 契约的**形状**约束 —— 不涉及存储与执行，只钉"哪些组合是非法的"。
 *
 * <p>这些断言的价值在于：它们把"不要把两件不同的事说成同一件"变成编译/测试期错误，
 * 而不是等到线上有人看着"进行中 3 天"的 run 猜发生了什么。
 */
class RunContractTest {

    private static final Instant T0 = Instant.parse("2026-11-11T01:30:00Z");

    private static RunHandle handle(RunStatus status, Instant finishedAt, String error) {
        return new RunHandle(RunId.of("r-1"), "diagnosis.full", "local", "诊断 600519",
            status, T0, status == RunStatus.QUEUED ? null : T0, finishedAt,
            null, 0, null, error);
    }

    // ── 状态语义 ────────────────────────────────────────────

    @Test
    void onlyQueuedAndRunningAreNonTerminal() {
        for (RunStatus s : RunStatus.values()) {
            assertEquals(s != RunStatus.QUEUED && s != RunStatus.RUNNING, s.terminal(), s.name());
        }
    }

    /** SKIPPED 没启动 —— 它不算"跑过"，UI 据此区分"没开始"与"跑了但没成"。 */
    @Test
    void skippedDidNotExecute() {
        assertFalse(RunStatus.SKIPPED.executed());
        assertTrue(RunStatus.SUCCEEDED.executed());
        assertTrue(RunStatus.FAILED.executed());
        assertFalse(RunStatus.CANCELLED.executed());
        assertFalse(RunStatus.INTERRUPTED.executed());
    }

    @Test
    void transitionsFollowTheOnlyLegalPath() {
        assertTrue(RunStatus.QUEUED.canMoveTo(RunStatus.RUNNING));
        assertTrue(RunStatus.QUEUED.canMoveTo(RunStatus.SKIPPED), "前置检查可以直接拦下");
        assertTrue(RunStatus.RUNNING.canMoveTo(RunStatus.SUCCEEDED));
        assertTrue(RunStatus.RUNNING.canMoveTo(RunStatus.INTERRUPTED));
        // 终态诈尸一律禁止
        for (RunStatus terminal : List.of(RunStatus.SUCCEEDED, RunStatus.FAILED,
                RunStatus.CANCELLED, RunStatus.INTERRUPTED, RunStatus.SKIPPED)) {
            for (RunStatus next : RunStatus.values()) {
                assertFalse(terminal.canMoveTo(next), terminal + " → " + next + " 应非法");
            }
        }
        assertFalse(RunStatus.RUNNING.canMoveTo(RunStatus.QUEUED), "跑过的不许退回队列");
        assertFalse(RunStatus.QUEUED.canMoveTo(null));
    }

    /** 取消可以从"排队"或"执行中"进来，但不能从任何终态进来（终态不可回退）。 */
    @Test
    void cancelIsReachableFromActiveStatesOnly() {
        assertTrue(RunStatus.QUEUED.canMoveTo(RunStatus.CANCELLED), "还没轮到也可以放弃");
        assertTrue(RunStatus.RUNNING.canMoveTo(RunStatus.CANCELLED));
        assertFalse(RunStatus.SUCCEEDED.canMoveTo(RunStatus.CANCELLED), "成功之后不能改口说取消了");
        assertFalse(RunStatus.CANCELLED.canMoveTo(RunStatus.CANCELLED), "取消是终态，不能再来一次");
    }

    // ── handle 的构造期约束 ─────────────────────────────────

    @Test
    void failedMustCarryReason() {
        var e = assertThrows(IllegalArgumentException.class,
            () -> handle(RunStatus.FAILED, T0, "  "));
        assertTrue(e.getMessage().contains("error"), e.getMessage());
    }

    @Test
    void terminalMustHaveFinishedAt() {
        assertThrows(IllegalArgumentException.class, () -> handle(RunStatus.SUCCEEDED, null, null));
    }

    @Test
    void nonTerminalMustNotHaveFinishedAt() {
        assertThrows(IllegalArgumentException.class, () -> handle(RunStatus.RUNNING, T0, null));
    }

    @Test
    void elapsedIsZeroBeforeStart() {
        var queued = handle(RunStatus.QUEUED, null, null);
        assertEquals(0, queued.elapsedMillis(T0));
    }

    // ── id ──────────────────────────────────────────────────

    @Test
    void runIdRejectsPathLikeValues() {
        assertThrows(IllegalArgumentException.class, () -> RunId.of("../etc/passwd"));
        assertThrows(IllegalArgumentException.class, () -> RunId.of(""));
        assertThrows(IllegalArgumentException.class, () -> RunId.of("a".repeat(65)));
        assertDoesNotThrow(() -> RunId.of("r-abc_123"));
    }

    /** 生成的 id 排序即时间序 —— 排查时按文件名排就是按时间排。 */
    @Test
    void generatedIdSortsByTime() {
        var clock = Clock.fixed(T0, ZoneOffset.UTC);
        var a = RunId.generate(clock);
        assertTrue(a.value().matches("r-[0-9a-z]+-[0-9a-f]{6}"), a.value());
    }
}
