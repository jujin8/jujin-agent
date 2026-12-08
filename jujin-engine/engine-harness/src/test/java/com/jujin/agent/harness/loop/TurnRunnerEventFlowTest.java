package com.jujin.agent.harness.loop;

import com.jujin.agent.session.InMemorySessionRepository;
import com.jujin.agent.storage.AccountContext;
import com.jujin.agent.session.SessionStore;
import com.jujin.agent.harness.session.SessionHub;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * **真跑一轮，事件流必须自洽** —— 这是"分组 + 规整"这套结构真的落地了的证据。
 *
 * <p>规整器本身（{@code SessionEventNormalizerTest}）证明它认得坏流；这条证明
 * **我们的生产路径产出的是好流**。两者缺一不可：只有前者，等于写了一堆没人用的检查。
 *
 * <p>不改任何行为：事件类型名、顺序、载荷一字未变，只是现在能被断言了。
 */
class TurnRunnerEventFlowTest {

    private static final String ACC = AccountContext.LOCAL_ID;

    private static TurnRunner runner(SessionStore store) {
        return new TurnRunner(store, new SessionHub(store));
    }

    /** 一轮里发工具开始/增量/工具结束：流应自洽（工具成对、增量在轮内）。 */
    @Test
    void toolAndDeltaEventsPairUpWithinTheTurn(@TempDir Path dir) {
        var store = new SessionStore(new InMemorySessionRepository());
        var turns = runner(store);

        var r = turns.run(ACC, "s1", ctx -> {
            ctx.events().accept("tool_started",
                Map.of("toolCallId", "c1", "tool", "get_quote", "turn", 1));
            ctx.events().accept("model_delta", Map.of("text", "正在查…"));
            ctx.events().accept("tool_finished",
                Map.of("toolCallId", "c1", "tool", "get_quote", "ok", true, "turn", 1));
            return "done";
        }, null);

        assertTrue(r.ok(), "这一轮应正常结束");
        var violations = store.violations(ACC, "s1");
        assertTrue(violations.isEmpty(), "事件流必须自洽，实际: " + violations);
    }

    /** 没有工具、只有正文：同样自洽。 */
    @Test
    void plainTurnIsConsistent(@TempDir Path dir) {
        var store = new SessionStore(new InMemorySessionRepository());
        runner(store).run(ACC, "s2", ctx -> {
            ctx.events().accept("model_delta", Map.of("text", "答"));
            return "done";
        }, null);

        assertTrue(store.violations(ACC, "s2").isEmpty(),
            "实际: " + store.violations(ACC, "s2"));
    }

    /** 一轮抛异常：仍然不得留下"开了没关"的工具或轮外的增量。 */
    @Test
    void failedTurnIsStillConsistent(@TempDir Path dir) {
        var store = new SessionStore(new InMemorySessionRepository());
        var turns = runner(store);

        turns.run(ACC, "s3", ctx -> {
            ctx.events().accept("tool_started",
                Map.of("toolCallId", "c1", "tool", "boom", "turn", 1));
            ctx.events().accept("tool_finished",
                Map.of("toolCallId", "c1", "tool", "boom", "ok", false, "turn", 1));
            throw new IllegalStateException("工具之后炸了");
        }, null);

        assertTrue(store.violations(ACC, "s3").isEmpty(),
            "失败轮也必须自洽，实际: " + store.violations(ACC, "s3"));
        assertEquals(SessionStore.TurnState.IDLE, store.storedTurnState(ACC, "s3"),
            "失败也要收尾成 IDLE（不能停在 RUNNING）");
    }

    /** 多轮连续：每轮独立记账，不因上一轮欠账误报。 */
    @Test
    void consecutiveTurnsAreScopedIndependently(@TempDir Path dir) {
        var store = new SessionStore(new InMemorySessionRepository());
        var turns = runner(store);

        for (int i = 0; i < 3; i++) {
            final String id = "c" + i;
            turns.run(ACC, "s4", ctx -> {
                ctx.events().accept("tool_started", Map.of("toolCallId", id, "turn", 1));
                ctx.events().accept("tool_finished", Map.of("toolCallId", id, "turn", 1));
                return "ok";
            }, null);
        }

        assertTrue(store.violations(ACC, "s4").isEmpty(),
            "实际: " + store.violations(ACC, "s4"));
    }

    /** 反例：手工往流里塞一个"开了没关"的工具，规整器必须抓到。 */
    @Test
    void intentionallyBrokenStreamIsCaught(@TempDir Path dir) {
        var store = new SessionStore(new InMemorySessionRepository());
        runner(store).run(ACC, "s5", ctx -> {
            ctx.events().accept("tool_started",
                Map.of("toolCallId", "never-finished", "turn", 1));
            return "ok";
        }, null);

        var violations = store.violations(ACC, "s5");
        assertEquals(1, violations.size(), "应恰好报一条: " + violations);
        assertEquals(com.jujin.agent.runtime.event.SessionEventNormalizer.Kind.UNCLOSED_TOOL_CALL,
            violations.get(0).kind());
    }

    /** 事件类型名/分组对得上：生命周期不可过滤、进度归 PROGRESS。 */
    @Test
    void groupsAreBoundToTypesNotToCallSites(@TempDir Path dir) {
        var store = new SessionStore(new InMemorySessionRepository());
        runner(store).run(ACC, "s6", ctx -> {
            ctx.events().accept("diagnosis_node", Map.of("progress", 10));
            return "ok";
        }, null);

        var types = store.events(ACC, "s6").stream()
            .map(com.jujin.agent.runtime.event.EventProtocol.Envelope::type).distinct().toList();
        assertTrue(types.contains("turn_state"), types.toString());
        assertTrue(types.contains("diagnosis_node"), "进度类型名保持原样（不改线上格式）");
        assertTrue(com.jujin.agent.runtime.event.EventProtocol.isRequired("turn_state"));
        assertFalse(com.jujin.agent.runtime.event.EventProtocol.isRequired("diagnosis_node"));
    }

    private static final List<String> UNUSED = List.of();
}
