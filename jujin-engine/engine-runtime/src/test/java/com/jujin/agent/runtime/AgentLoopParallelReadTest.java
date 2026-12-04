package com.jujin.agent.runtime;

import com.jujin.agent.runtime.core.AgentEvent;
import com.jujin.agent.runtime.core.AgentModel;
import com.jujin.agent.runtime.core.AgentReply;
import com.jujin.agent.runtime.core.AgentToolCall;
import com.jujin.agent.runtime.core.Sensitivity;
import com.jujin.agent.runtime.core.ToolSpec;
import com.jujin.agent.runtime.loop.AgentLoop;
import com.jujin.agent.runtime.tool.Tool;
import com.jujin.agent.runtime.tool.ToolRegistry;
import com.jujin.agent.runtime.tool.ToolResult;
import org.junit.jupiter.api.Test;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/** 同一轮的只读工具并行执行；写入工具仍严格串行。 */
class AgentLoopParallelReadTest {

    private static final class ScriptedModel implements AgentModel {
        private final Deque<AgentReply> script = new ArrayDeque<>();
        ScriptedModel then(AgentReply t) { script.add(t); return this; }
        @Override public AgentReply next(List<com.jujin.agent.runtime.core.AgentMessage> history,
                                         List<ToolSpec> tools) {
            return script.isEmpty() ? AgentReply.finalText("done") : script.poll();
        }
    }

    private static Tool blockingTool(String name, Sensitivity sensitivity,
                                     CountDownLatch barrier, AtomicInteger active,
                                     AtomicInteger maxActive) {
        return new Tool() {
            @Override public String name() { return name; }
            @Override public String description() { return name; }
            @Override public Sensitivity sensitivity() { return sensitivity; }
            @Override public Map<String, Object> parametersSchema() {
                return Map.of("type", "object");
            }
            @Override public ToolResult invoke(Map<String, Object> args) throws Exception {
                int now = active.incrementAndGet();
                maxActive.accumulateAndGet(now, Math::max);
                try {
                    barrier.countDown();
                    boolean together = barrier.await(1, TimeUnit.SECONDS);
                    return ToolResult.ok(together ? "together" : "alone");
                } finally {
                    active.decrementAndGet();
                }
            }
        };
    }

    private static AgentToolCall call(String id, String tool) {
        return AgentReply.call(id, tool, Map.of());
    }

    @Test
    void readOnlyToolsInOneBatchRunConcurrently() {
        var barrier = new CountDownLatch(2);
        var active = new AtomicInteger();
        var maxActive = new AtomicInteger();
        var registry = new ToolRegistry()
            .register(blockingTool("read_a", Sensitivity.READ, barrier, active, maxActive))
            .register(blockingTool("read_b", Sensitivity.READ, barrier, active, maxActive));
        var model = new ScriptedModel()
            .then(AgentReply.calls(call("c1", "read_a"), call("c2", "read_b")))
            .then(AgentReply.finalText("汇总"));
        var events = new ArrayList<AgentEvent>();

        var outcome = new AgentLoop(AgentLoop.DEFAULT_MAX_TURNS, 4, events::add)
            .run(model, registry, "并行读");

        assertTrue(outcome.normal());
        assertEquals(2, outcome.toolCalls());
        assertEquals(2, maxActive.get(), "两个只读工具必须同时在跑");
        var finished = events.stream().filter(e -> e instanceof AgentEvent.ToolFinished)
            .map(AgentEvent.ToolFinished.class::cast).toList();
        assertEquals(List.of("c1", "c2"), finished.stream().map(AgentEvent.ToolFinished::toolCallId).toList(),
            "事件仍按模型给出的调用顺序回放");
        var toolMessages = outcome.transcript().stream()
            .filter(m -> m.role() == com.jujin.agent.runtime.core.AgentMessage.Role.TOOL)
            .map(com.jujin.agent.runtime.core.AgentMessage::text).toList();
        assertEquals(List.of("together", "together"), toolMessages);
    }

    @Test
    void writeToolsStaySequential() {
        var barrier = new CountDownLatch(2);
        var active = new AtomicInteger();
        var maxActive = new AtomicInteger();
        var registry = new ToolRegistry()
            .register(blockingTool("write_a", Sensitivity.WRITE, barrier, active, maxActive))
            .register(blockingTool("write_b", Sensitivity.WRITE, barrier, active, maxActive));
        var model = new ScriptedModel()
            .then(AgentReply.calls(call("c1", "write_a"), call("c2", "write_b")))
            .then(AgentReply.finalText("完成"));

        var outcome = new AgentLoop(AgentLoop.DEFAULT_MAX_TURNS, 4, e -> { })
            .run(model, registry, "串行写");

        assertTrue(outcome.normal());
        assertEquals(1, maxActive.get(), "写入工具不能并行执行");
        var toolMessages = outcome.transcript().stream()
            .filter(m -> m.role() == com.jujin.agent.runtime.core.AgentMessage.Role.TOOL)
            .map(com.jujin.agent.runtime.core.AgentMessage::text).toList();
        assertEquals(List.of("alone", "together"), toolMessages);
    }
}
