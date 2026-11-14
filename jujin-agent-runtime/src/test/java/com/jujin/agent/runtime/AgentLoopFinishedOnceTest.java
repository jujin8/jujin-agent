package com.jujin.agent.runtime;

import org.junit.jupiter.api.Test;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import com.jujin.agent.runtime.core.AgentReply;
import com.jujin.agent.runtime.core.AgentMessage;
import com.jujin.agent.runtime.tool.Tool;
import com.jujin.agent.runtime.tool.ToolResult;
import com.jujin.agent.runtime.tool.ToolRegistry;
import com.jujin.agent.runtime.core.ToolSpec;
import com.jujin.agent.runtime.core.AgentEvent;
import com.jujin.agent.runtime.core.AgentModel;
import com.jujin.agent.runtime.loop.AgentLoop;
import com.jujin.agent.runtime.core.StopReason;

/**
 * {@code finished} **恰好一次** —— 所有结束路径都要满足，包括"被异常掀翻"。
 *
 * <p>为什么这条值得单独一组用例：漏发不会报错。服务端日志一切正常，
 * 客户端按 {@code finished} 收摊就永远停在"思考中"；重发也不会报错，
 * 只是后半段正文被丢掉。两种坏法都只能靠断言发现。
 */
class AgentLoopFinishedOnceTest {

    private static final class ScriptedModel implements AgentModel {
        private final Deque<Object> script = new ArrayDeque<>();

        ScriptedModel then(AgentReply t) { script.add(t); return this; }

        /** 下一轮直接抛（模拟上游异常/Error，看循环是否还能收尾）。 */
        ScriptedModel thenThrow(Throwable t) { script.add(t); return this; }

        @Override public AgentReply next(List<AgentMessage> history, List<ToolSpec> tools) {
            var next = script.poll();
            if (next == null) return AgentReply.finalText("（剧本用尽）");
            if (next instanceof Throwable t) {
                switch (t) {
                    case RuntimeException r -> throw r;
                    case Error e -> throw e;
                    default -> throw new IllegalStateException(t);
                }
            }
            return (AgentReply) next;
        }
    }

    /** 记下模型收到的事件，用于断言方向与次数。 */
    private static List<AgentEvent> collect(AgentModel model, ToolRegistry reg, int maxTurns) {
        var seen = new ArrayList<AgentEvent>();
        new AgentLoop(maxTurns, AgentLoop.DEFAULT_MAX_TOOL_CALLS_PER_TURN, seen::add)
            .run(model, reg, "hi");
        return seen;
    }

    private static List<AgentEvent.Finished> finishedIn(List<AgentEvent> events) {
        return events.stream()
            .filter(AgentEvent.Finished.class::isInstance)
            .map(AgentEvent.Finished.class::cast)
            .toList();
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

    @Test
    void normalCompletionHasExactlyOneFinished() {
        var seen = collect(new ScriptedModel().then(AgentReply.finalText("答")),
            new ToolRegistry(), 5);

        var fin = finishedIn(seen);
        assertEquals(1, fin.size(), "正常收尾只有一条 finished");
        assertEquals(StopReason.MODEL_DONE, fin.get(0).reason());
        assertSame(AgentEvent.Finished.class, seen.get(seen.size() - 1).getClass(),
            "finished 必须是最后一条 —— 之后还有事件，客户端会以为轮没结束");
    }

    /** 模型调用抛 **Exception**：既有路径，reason 应是 MODEL_ERROR 而不是兜底的 ABORTED。 */
    @Test
    void modelExceptionStillReportsModelError() {
        var model = new ScriptedModel().thenThrow(new IllegalStateException("上游 500"));

        var fin = finishedIn(collect(model, new ToolRegistry(), 5));
        assertEquals(1, fin.size());
        assertEquals(StopReason.MODEL_ERROR, fin.get(0).reason(),
            "能说清原因的失败不该退化成 ABORTED");
    }

    /**
     * 模型调用抛 **Error**：`catch (Exception)` 挡不住，异常会穿出循环 ——
     * 但出口仍要补一条 finished，否则这一轮在客户端眼里没结束。
     */
    @Test
    void modelErrorStillClosesTheRun() {
        var model = new ScriptedModel().thenThrow(new StackOverflowError("解析器炸了"));
        var seen = new ArrayList<AgentEvent>();
        var loop = new AgentLoop(5, 5, seen::add);

        assertThrows(StackOverflowError.class, () -> loop.run(model, new ToolRegistry(), "hi"),
            "兜底收尾不得把异常吞掉");

        var fin = finishedIn(seen);
        assertEquals(1, fin.size(), "穿出去的异常也必须留下一条 finished");
        assertEquals(StopReason.ABORTED, fin.get(0).reason(),
            "被掀翻不等于模型报错，也不等于做完了");
        assertEquals(1, fin.get(0).turns(), "要说清在哪一轮被打断");
    }

    /** 工具抛 Error：tool_started 已经发出去了，finished 必须跟上，否则客户端一直显示"正在调用 X"。 */
    @Test
    void toolErrorStillClosesTheRun() {
        var reg = new ToolRegistry().register(tool("boom", () -> {
            throw new StackOverflowError("递归炸了");
        }));
        var model = new ScriptedModel()
            .then(AgentReply.calls(AgentReply.call("c1", "boom", Map.of())));

        var seen = new ArrayList<AgentEvent>();
        assertThrows(StackOverflowError.class,
            () -> new AgentLoop(5, 5, seen::add).run(model, reg, "hi"));

        var fin = finishedIn(seen);
        assertEquals(1, fin.size());
        assertEquals(StopReason.ABORTED, fin.get(0).reason());
        assertTrue(seen.stream().anyMatch(e -> e instanceof AgentEvent.ToolStarted),
            "这条流确实是「工具开了没关」的形态 —— 正是 finished(ABORTED) 要兜的场景");
        assertEquals(0, fin.get(0).toolCalls(), "没跑完的调用不计入 toolCalls");
    }

    /** 触顶也要恰好一条，且 reason 是 MAX_TURNS —— 不能被兜底那条盖掉成 ABORTED。 */
    @Test
    void maxTurnsHasExactlyOneFinished() {
        var reg = new ToolRegistry().register(tool("loop", () -> "ok"));
        var model = new ScriptedModel();
        for (int i = 0; i < 4; i++) {
            model.then(AgentReply.calls(AgentReply.call("c" + i, "loop", Map.of())));
        }

        var fin = finishedIn(collect(model, reg, 3));
        assertEquals(1, fin.size(), "触顶路径也只有一条");
        assertEquals(StopReason.MAX_TURNS, fin.get(0).reason());
    }

    /** 观察者自身故障不能把一轮对话搞死。 */
    @Test
    void brokenObserverDoesNotBreakTheRun() {
        var model = new ScriptedModel().then(AgentReply.finalText("答"));
        var loop = new AgentLoop(5, 5, e -> { throw new IllegalStateException("订阅方挂了"); });

        var outcome = assertDoesNotThrow(() -> loop.run(model, new ToolRegistry(), "hi"));
        assertTrue(outcome.normal());
    }
}
