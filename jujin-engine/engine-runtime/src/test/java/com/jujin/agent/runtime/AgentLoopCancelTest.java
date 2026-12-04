package com.jujin.agent.runtime;

import org.junit.jupiter.api.Test;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import com.jujin.agent.runtime.core.ToolSpec;
import com.jujin.agent.runtime.core.AgentEvent;
import com.jujin.agent.runtime.core.AgentModel;
import com.jujin.agent.runtime.core.AgentMessage;
import com.jujin.agent.runtime.core.AgentReply;
import com.jujin.agent.runtime.event.EventProtocol;
import com.jujin.agent.runtime.tool.Tool;
import com.jujin.agent.runtime.tool.ToolResult;
import com.jujin.agent.runtime.tool.ToolRegistry;
import com.jujin.agent.runtime.event.SessionEventNormalizer;
import com.jujin.agent.runtime.loop.AgentLoop;
import com.jujin.agent.runtime.core.StopReason;

/**
 * 停止（取消）在循环里的语义。
 *
 * <p>为什么不是"中断线程"：模型调用和工具调用都在等外部 IO，打断线程会让
 * "这次调用到底做没做"变成查不清的问题 —— 而工具是写盘、存报告、下单的。
 * 所以只在**轮与轮之间、工具与工具之间**停：那两个点上半件事都没开始。
 *
 * <p>停下来的这一轮必须以 {@link StopReason#ABORTED} 收尾。记成 {@code MODEL_DONE}
 * 等于对客户端说"做完了"，而用户明明按了停止。
 */
class AgentLoopCancelTest {

    private static final class ScriptedModel implements AgentModel {
        private final Deque<Object> script = new ArrayDeque<>();
        final AtomicInteger calls = new AtomicInteger();

        ScriptedModel then(AgentReply t) { script.add(t); return this; }

        /** 返回前先执行一段（模拟模型调用期间用户按了停止）。 */
        ScriptedModel then(AgentReply t, Runnable after) {
            script.add(new Returning(t, after));
            return this;
        }

        private record Returning(AgentReply reply, Runnable after) { }

        /** 抛之前先跑一段（模拟"上游炸了的同时用户刚好按了停止"）。 */
        ScriptedModel thenThrow(Throwable t, Runnable pre) {
            script.add(new Throwing(t, pre));
            return this;
        }

        private record Throwing(Throwable t, Runnable pre) { }

        @Override public AgentReply next(List<AgentMessage> history, List<ToolSpec> tools) {
            calls.incrementAndGet();
            var next = script.poll();
            if (next == null) return AgentReply.finalText("（剧本用尽）");
            if (next instanceof Throwing th) {
                if (th.pre() != null) th.pre().run();
                if (th.t() instanceof RuntimeException r) throw r;
                throw new IllegalStateException(th.t());
            }
            if (next instanceof Returning r) {
                if (r.after() != null) r.after().run();
                return r.reply();
            }
            return (AgentReply) next;
        }
    }

    private static Tool tool(String name, java.util.function.Supplier<String> body) {
        return new Tool() {
            @Override public String name() { return name; }
            @Override public String description() { return name; }
            @Override public Map<String, Object> parametersSchema() {
                return Map.of("type", "object", "properties", Map.of());
            }
            @Override public ToolResult invoke(Map<String, Object> args) throws Exception {
                return ToolResult.ok(invokeText(args));
            }

            private String invokeText(Map<String, Object> args) { return body.get(); }
        };
    }

    private static List<AgentEvent.Finished> finishedIn(List<AgentEvent> seen) {
        return seen.stream().filter(AgentEvent.Finished.class::isInstance)
            .map(AgentEvent.Finished.class::cast).toList();
    }

    /** 一开始就是停止状态：一条模型调用都不该发出。 */
    @Test
    void cancelledBeforeFirstTurnMakesNoModelCall() {
        var model = new ScriptedModel().then(AgentReply.finalText("不该跑到这里"));
        var seen = new ArrayList<AgentEvent>();

        var outcome = new AgentLoop(5, 5, seen::add)
            .run(model, new ToolRegistry(), List.of(), "hi", () -> true);

        assertEquals(0, model.calls.get(), "已经要停了就别再去问模型");
        assertEquals(StopReason.ABORTED, outcome.stop());
        assertNull(outcome.error(), "用户主动停止不是故障");
        assertEquals(1, finishedIn(seen).size());
        assertEquals(StopReason.ABORTED, finishedIn(seen).get(0).reason());
        assertTrue(seen.stream().noneMatch(e -> e instanceof AgentEvent.TurnStarted),
            "这一轮根本没开始，不该发 turn_started");
    }

    /** 一轮跑完后再停：已经跑完的那一轮要正常收尾，不再开下一轮。 */
    @Test
    void cancelBetweenTurnsStopsBeforeTheNextModelCall() {
        var cancelled = new AtomicBoolean(false);
        var reg = new ToolRegistry().register(tool("t", () -> {
            cancelled.set(true);   // 工具轮询到了停止（真实形态就是这样）
            return "结果";
        }));
        var model = new ScriptedModel()
            .then(AgentReply.calls(AgentReply.call("c1", "t", Map.of())))
            .then(AgentReply.finalText("最终答案"));
        var seen = new ArrayList<AgentEvent>();

        var outcome = new AgentLoop(5, 5, seen::add)
            .run(model, reg, List.of(), "hi", cancelled::get);

        assertEquals(StopReason.ABORTED, outcome.stop());
        assertEquals(1, model.calls.get(), "第二轮不该再问模型");
        assertEquals(1, outcome.turns());
        assertTrue(seen.stream().anyMatch(e -> e instanceof AgentEvent.ToolFinished),
            "已经开始的那次工具调用要正常收尾（不能留悬空的 tool_started）");
    }

    /** 一批工具里按了停止：正在跑的那个不打断，后面的不再开。 */
    @Test
    void cancelStopsStartingFurtherTools() {
        var ran = new ArrayList<String>();
        var cancelled = new AtomicBoolean(false);
        var reg = new ToolRegistry()
            .register(tool("a", () -> { ran.add("a"); cancelled.set(true); return "A"; }))
            .register(tool("b", () -> { ran.add("b"); return "B"; }));
        var model = new ScriptedModel()
            .then(AgentReply.calls(
                AgentReply.call("c1", "a", Map.of()),
                AgentReply.call("c2", "b", Map.of())));
        var seen = new ArrayList<AgentEvent>();

        var outcome = new AgentLoop(5, 5, seen::add)
            .run(model, reg, List.of(), "hi", cancelled::get);

        assertEquals(List.of("a"), ran, "第二个工具不该被执行");
        assertEquals(StopReason.ABORTED, outcome.stop());
        assertEquals(1, outcome.toolCalls());
        // 只发了一次 tool_started（abort 的那个连 started 都没有）
        assertEquals(1, seen.stream().filter(e -> e instanceof AgentEvent.ToolStarted).count());
        assertTrue(SessionEventNormalizer.scan(envelopes(seen)).stream()
            .noneMatch(v -> v.kind() == SessionEventNormalizer.Kind.UNCLOSED_TOOL_CALL),
            "停止不能让事件流里留下开着的工具");
    }

    /** 停止同时上游报错：按"被停止"记，不按"模型失败"记（排查方向完全不同）。 */
    @Test
    void cancelWinsOverModelFailure() {
        var cancelled = new AtomicBoolean(false);
        var model = new ScriptedModel().thenThrow(new IllegalStateException("连接被重置"),
            () -> cancelled.set(true));   // 炸的同一瞬间用户按了停止
        var seen = new ArrayList<AgentEvent>();

        var outcome = new AgentLoop(5, 5, seen::add)
            .run(model, new ToolRegistry(), List.of(), "hi", cancelled::get);

        assertEquals(StopReason.ABORTED, outcome.stop(), "用户按了停止，就别把方向引到上游");
        assertEquals(StopReason.ABORTED, finishedIn(seen).get(0).reason());
    }

    /** 最后一批工具里停止，恰好触到轮数上限：不能被 MAX_TURNS 盖成"做完了"。 */
    @Test
    void cancelOnLastToolAtMaxTurnsIsAborted() {
        var cancelled = new AtomicBoolean(false);
        var reg = new ToolRegistry().register(tool("a", () -> {
            cancelled.set(true);
            return "A";
        }));
        var model = new ScriptedModel()
            .then(AgentReply.calls(AgentReply.call("c1", "a", Map.of())));
        var seen = new ArrayList<AgentEvent>();

        var outcome = new AgentLoop(1, 5, seen::add)
            .run(model, reg, List.of(), "hi", cancelled::get);

        assertEquals(StopReason.ABORTED, outcome.stop());
        assertEquals(1, model.calls.get());
        assertEquals(StopReason.ABORTED, finishedIn(seen).get(0).reason());
    }

    /** 模型调用期间停止：完整响应也不能被记成 MODEL_DONE。 */
    @Test
    void cancelDuringModelCallIsAbortedNotModelDone() {
        var cancelled = new AtomicBoolean(false);
        var model = new ScriptedModel()
            .then(AgentReply.finalText("这半句话不该被当成完成"), () -> cancelled.set(true));
        var seen = new ArrayList<AgentEvent>();

        var outcome = new AgentLoop(5, 5, seen::add)
            .run(model, new ToolRegistry(), List.of(), "hi", cancelled::get);

        assertEquals(StopReason.ABORTED, outcome.stop());
        assertNull(outcome.error(), "用户主动停止不是故障");
        assertEquals(1, model.calls.get());
        assertEquals(1, finishedIn(seen).size());
        assertEquals(StopReason.ABORTED, finishedIn(seen).get(0).reason());
        assertTrue(seen.stream().noneMatch(e -> e instanceof AgentEvent.ModelResponded),
            "停止后不能再把这次响应当成正常模型回复广播出去");
    }

    /** 没有取消探针时行为一字不变（默认路径）。 */
    @Test
    void noProbeMeansNoCancellation() {
        var model = new ScriptedModel().then(AgentReply.finalText("答"));
        var outcome = new AgentLoop().run(model, new ToolRegistry(), "hi");
        assertEquals(StopReason.MODEL_DONE, outcome.stop());
    }

    /** 停止后的流仍要自洽（finished 恰好一次）。 */
    @Test
    void abortedStreamIsSelfConsistent() {
        var reg = new ToolRegistry().register(tool("a", () -> "A"));
        var model = new ScriptedModel()
            .then(AgentReply.calls(AgentReply.call("c1", "a", Map.of())));
        var seen = new ArrayList<AgentEvent>();

        new AgentLoop(5, 5, seen::add).run(model, reg, List.of(), "hi", () -> true);

        var violations = SessionEventNormalizer.scan(envelopes(seen));
        assertTrue(violations.isEmpty(), "实际: " + violations);
    }

    /** 把循环事件包成协议信封（顺序即 seq）。 */
    private static List<EventProtocol.Envelope> envelopes(List<AgentEvent> events) {
        long seq = 0;
        var out = new ArrayList<EventProtocol.Envelope>();
        for (var e : events) {
            out.add(new EventProtocol.Envelope(EventProtocol.VERSION, ++seq,
                EventProtocol.typeOf(e), seq, EventProtocol.dataOf(e)));
        }
        return out;
    }
}
