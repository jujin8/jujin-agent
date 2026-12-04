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
import com.jujin.agent.runtime.core.ToolSpec;
import com.jujin.agent.runtime.core.AgentModel;
import com.jujin.agent.runtime.tool.ToolRegistry;
import com.jujin.agent.runtime.tool.ToolGate;
import com.jujin.agent.runtime.context.ContextPolicy;
import com.jujin.agent.runtime.core.StopReason;
import com.jujin.agent.runtime.tool.ToolPolicy;
import com.jujin.agent.runtime.loop.AgentLoop;
import com.jujin.agent.runtime.core.AgentEvent;

/**
 * 工具调用时限 —— 唯一能真正解掉"界面永远转圈"的地方。
 *
 * <p>模型调用本来就有 deadline（连接 30s / 发送 150s / 请求 120s），**工具没有任何超时**。
 * 一个卡在 socket read 里的工具会让整轮永远挂住，而心跳照样健康（心跳只证明进程活着）。
 */
class ToolTimeoutTest {

    private static final class ScriptedModel implements AgentModel {
        private final Deque<AgentReply> script = new ArrayDeque<>();
        ScriptedModel then(AgentReply t) { script.add(t); return this; }
        @Override public AgentReply next(List<AgentMessage> history, List<ToolSpec> tools) {
            return script.isEmpty() ? AgentReply.finalText("（用尽）") : script.poll();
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

    /**
     * 卡住的工具：超时后**这一轮继续**，把超时当工具结果回灌。
     *
     * <p>这是关键断言 —— 超时不能让整轮失败，模型应该有机会换个查法。
     */
    @Test
    void hungToolTimesOutAndTheTurnCompletes() {
        var reg = new ToolRegistry().register(tool("hang", () -> {
            try {
                Thread.sleep(30_000);           // 模拟卡死的 socket read
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return "never";
        }));
        var model = new ScriptedModel()
            .then(AgentReply.calls(AgentReply.call("c1", "hang", Map.of())))
            .then(AgentReply.finalText("那我换个方式查"));
        var seen = new ArrayList<AgentEvent>();

        long t0 = System.currentTimeMillis();
        var outcome = new AgentLoop(5, 5, seen::add, ToolGate.permissive(),
            ContextPolicy.DEFAULT, new ToolPolicy(150)).run(model, reg, List.of(), "查");
        long elapsed = System.currentTimeMillis() - t0;

        assertTrue(elapsed < 5_000, "不该等工具：实际 " + elapsed + "ms");
        assertEquals(StopReason.MODEL_DONE, outcome.stop(), "超时是工具失败，不是整轮失败");
        assertEquals(1, outcome.toolFailures());
        assertEquals(2, outcome.turns(), "模型要拿到超时结果并继续下一轮");

        var finished = seen.stream().filter(e -> e instanceof AgentEvent.ToolFinished)
            .map(e -> (AgentEvent.ToolFinished) e).toList();
        assertEquals(1, finished.size());
        assertFalse(finished.get(0).ok());
        assertTrue(finished.get(0).error().contains("没有返回"), finished.get(0).error());
    }

    /** 超时信息要能指导模型换策略（不是一句"失败了"）。 */
    @Test
    void timeoutMessageTellsTheModelWhatToDo() {
        var reg = new ToolRegistry().register(tool("hang", () -> {
            try { Thread.sleep(10_000); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            return "x";
        }));
        var model = new ScriptedModel().then(AgentReply.calls(AgentReply.call("c1", "hang", Map.of())));

        var outcome = new AgentLoop(3, 3, e -> { }, ToolGate.permissive(),
            ContextPolicy.DEFAULT, new ToolPolicy(100)).run(model, reg, List.of(), "查");

        // 回灌给模型的**工具结果**（不是事件里的短错误）必须带"下一步怎么办"
        var toModel = outcome.transcript().stream()
            .filter(m -> m.role() == AgentMessage.Role.TOOL)
            .map(AgentMessage::text).findFirst().orElse("");
        assertTrue(toModel.contains("缩小范围") || toModel.contains("更轻"),
            "要说清下一步怎么办: " + toModel);
        assertTrue(toModel.contains("没有返回"), toModel);
    }

    /** 正常工具不受影响（时限只在超时那一刻起作用）。 */
    @Test
    void fastToolIsUnaffected() {
        var reg = new ToolRegistry().register(tool("ok", () -> "结果"));
        var model = new ScriptedModel()
            .then(AgentReply.calls(AgentReply.call("c1", "ok", Map.of())))
            .then(AgentReply.finalText("好"));

        var outcome = new AgentLoop(5, 5, e -> { }, ToolGate.permissive(),
            ContextPolicy.DEFAULT, new ToolPolicy(120_000)).run(model, reg, List.of(), "查");

        assertEquals(StopReason.MODEL_DONE, outcome.stop());
        assertEquals(0, outcome.toolFailures());
    }

    /** 工具抛出的异常仍按原来的方式回灌（时限没有改变失败语义）。 */
    @Test
    void toolExceptionStillPropagatesAsResult() {
        var reg = new ToolRegistry().register(tool("boom", () -> { throw new IllegalStateException("炸了"); }));
        var model = new ScriptedModel()
            .then(AgentReply.calls(AgentReply.call("c1", "boom", Map.of())))
            .then(AgentReply.finalText("换个办法"));

        var outcome = new AgentLoop(5, 5, e -> { }, ToolGate.permissive(),
            ContextPolicy.DEFAULT, new ToolPolicy(1_000)).run(model, reg, List.of(), "查");

        assertEquals(StopReason.MODEL_DONE, outcome.stop());
        assertEquals(1, outcome.toolFailures());
    }

    /** 不限时（timeoutMs<=0）时不建执行器，直接调 —— 对照路径也要能跑。 */
    @Test
    void unboundedPolicyRunsInline() {
        var reg = new ToolRegistry().register(tool("ok", () -> "结果"));
        var model = new ScriptedModel()
            .then(AgentReply.calls(AgentReply.call("c1", "ok", Map.of())))
            .then(AgentReply.finalText("好"));

        var outcome = new AgentLoop(5, 5, e -> { }, ToolGate.permissive(),
            ContextPolicy.DEFAULT, ToolPolicy.UNBOUNDED).run(model, reg, List.of(), "查");

        assertEquals(StopReason.MODEL_DONE, outcome.stop());
        assertEquals(0, outcome.toolFailures());
    }
}
