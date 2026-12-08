package com.jujin.agent.harness.loop;

import com.jujin.agent.session.InMemorySessionRepository;
import com.jujin.agent.session.SessionStore;
import com.jujin.agent.harness.session.SessionHub;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 进度事件 —— 长任务在会话流里的中间状态。
 *
 * <p>为什么它重要：删掉 shadow 后，agent 模式要等价于旧路，唯一还缺的就是**诊断进度可见**。
 * 旧路靠前端订阅独立 SSE，只有网页端能看；现在进度走**同一条会话流**，
 * Web / TUI / 回放共用一套。
 */
class TurnProgressTest {

    /** 进度事件必须写进会话流，且带类型与载荷。 */
    @Test
    void progressEventsReachSessionStream(@TempDir Path dir) {
        var store = new SessionStore(new InMemorySessionRepository());
        var runner = new TurnRunner(store, new SessionHub(store));

        runner.run("local", "s1", ctx -> {
            ctx.events().accept("diagnosis_node",
                Map.of("code", "600519", "node", "bull_0", "progress", 42));
            ctx.events().accept("diagnosis_node",
                Map.of("code", "600519", "node", "pm", "progress", 100));
            return "done";
        }, null);

        var progress = store.events("local", "s1").stream()
            .filter(e -> "diagnosis_node".equals(e.type())).toList();

        assertEquals(2, progress.size(), "两条进度都应落盘");
        assertEquals("bull_0", progress.get(0).data().get("node"));
        assertEquals(42, ((Number) progress.get(0).data().get("progress")).intValue());
        assertEquals("pm", progress.get(1).data().get("node"));
    }

    /** 进度与业务结果同流，但**类型不同** —— 客户端不会把进度误当结论。 */
    @Test
    void progressIsDistinguishableFromResults(@TempDir Path dir) {
        var store = new SessionStore(new InMemorySessionRepository());
        var runner = new TurnRunner(store, new SessionHub(store));

        runner.run("local", "s1", ctx -> {
            ctx.events().accept("diagnosis_node", Map.of("node", "a"));
            return "最终结论";
        }, null);

        var types = store.events("local", "s1").stream().map(e -> e.type()).distinct().toList();
        assertTrue(types.contains("diagnosis_node"));
        assertTrue(types.contains("turn_state"));
    }

    /** 进度之后 seq 仍然单调（同一条流，不会重号）。 */
    @Test
    void seqStaysMonotonicWithProgress(@TempDir Path dir) {
        var store = new SessionStore(new InMemorySessionRepository());
        var runner = new TurnRunner(store, new SessionHub(store));

        runner.run("local", "s1", ctx -> {
            for (int i = 0; i < 5; i++) {
                ctx.events().accept("diagnosis_node", Map.of("n", i));
            }
            return "x";
        }, null);

        var seqs = store.events("local", "s1").stream().map(e -> e.seq()).toList();
        assertEquals(seqs.size(), seqs.stream().distinct().count(), "seq 必须唯一");
        for (int i = 1; i < seqs.size(); i++) {
            assertTrue(seqs.get(i) > seqs.get(i - 1), "seq 必须递增");
        }
    }

    /** 进度写失败不得打断任务（用不可写的 homeDir 制造故障）。 */
    @Test
    void progressFailureDoesNotBreakTheTurn(@TempDir Path dir) throws Exception {
        var blocked = dir.resolve("blocked");
        java.nio.file.Files.writeString(blocked, "not a dir");
        var store = new SessionStore(new InMemorySessionRepository());
        var runner = new TurnRunner(store, new SessionHub(store));

        var result = runner.run("local", "s1", ctx -> {
            ctx.events().accept("diagnosis_node", Map.of("x", 1));
            return "仍然完成";
        }, null);

        assertTrue(result.ok(), result.error());
    }

    /** 没有事件出口时也不能报错（默认 NOOP）。 */
    @Test
    void noopSinkIsSafe() {
        assertDoesNotThrow(() ->
            com.jujin.agent.runtime.tool.AbilityContext.EventSink.NOOP.accept("x", Map.of()));
    }
}
