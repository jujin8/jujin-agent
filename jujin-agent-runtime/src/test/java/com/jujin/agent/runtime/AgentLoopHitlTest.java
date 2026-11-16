package com.jujin.agent.runtime;

import com.jujin.agent.runtime.core.*;
import com.jujin.agent.runtime.loop.AgentLoop;
import com.jujin.agent.runtime.tool.*;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/** HITL 暂停在 tool_calls 之前；resume 只执行用户批准的那一次调用。 */
class AgentLoopHitlTest {

    private static ToolRegistry registry(AtomicInteger executed) {
        var tool = new Tool() {
            @Override public String name() { return "save_report"; }
            @Override public String description() { return "写报告"; }
            @Override public Sensitivity sensitivity() { return Sensitivity.WRITE; }
            @Override public Map<String, Object> parametersSchema() {
                return Map.of("type", "object", "properties", Map.of());
            }
            @Override public ToolResult invoke(Map<String, Object> args) {
                executed.incrementAndGet();
                return ToolResult.ok("saved");
            }
        };
        return new ToolRegistry().register(tool);
    }

    private static AgentModel model() {
        var calls = new AtomicInteger();
        return (history, tools) -> calls.getAndIncrement() == 0
            ? new AgentReply(List.of(AgentReply.call("c1", "save_report", Map.of())),
                List.of(new AgentContentBlock.Text("准备写报告")),
                ModelStopReason.TOOL_USE, ModelUsage.empty())
            : AgentReply.finalText("完成");
    }

    private static ToolGate ask() {
        return spec -> spec == null ? ToolGate.Decision.DENY : ToolGate.Decision.ASK;
    }

    @Test
    void pauseDoesNotExecuteAndResumeExecutesApprovedCall() {
        var executed = new AtomicInteger();
        var model = model();
        var loop = new AgentLoop(4, 2, e -> { }, ask());
        var paused = loop.run(model, registry(executed), "写报告");

        assertEquals(StopReason.HITL_PENDING, paused.stop());
        assertEquals(0, executed.get(), "暂停前不得执行待审批工具");
        assertEquals(1, paused.pendingCalls().size());
        assertEquals("c1", paused.pendingCalls().get(0).callId());
        assertEquals("准备写报告", paused.finalText());

        var resumed = loop.runResume(model, registry(executed), paused.transcript(),
            List.of(new AgentLoop.ToolApproval("c1", "save_report", Map.of(), true)),
            null, null);

        assertEquals(StopReason.MODEL_DONE, resumed.stop(), resumed.error());
        assertEquals(1, executed.get(), "resume 执行一次且只一次");
        assertTrue(resumed.transcript().stream().anyMatch(m ->
            m.role() == AgentMessage.Role.TOOL && "c1".equals(m.toolCallId())));
    }

    @Test
    void deniedCallIsReturnedAsToolResultWithoutExecution() {
        var executed = new AtomicInteger();
        var model = model();
        var loop = new AgentLoop(4, 2, e -> { }, ask());
        var paused = loop.run(model, registry(executed), "写报告");

        var resumed = loop.runResume(model, registry(executed), paused.transcript(),
            List.of(new AgentLoop.ToolApproval("c1", "save_report", Map.of(), false)),
            null, null);

        assertEquals(StopReason.MODEL_DONE, resumed.stop(), resumed.error());
        assertEquals(0, executed.get(), "拒绝不能执行工具");
        assertTrue(resumed.transcript().stream().anyMatch(m ->
            m.role() == AgentMessage.Role.TOOL && "c1".equals(m.toolCallId())
                && m.text().contains("拒绝")));
    }
}
