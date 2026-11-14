package com.jujin.agent.runtime.loop;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import com.jujin.agent.runtime.tool.Tool;
import com.jujin.agent.runtime.tool.ToolResult;
import com.jujin.agent.runtime.core.AgentModel;
import com.jujin.agent.runtime.core.AgentReply;
import com.jujin.agent.runtime.loop.AgentLoop;
import com.jujin.agent.runtime.core.Sensitivity;
import com.jujin.agent.runtime.core.AgentMessage;
import com.jujin.agent.runtime.core.ToolSpec;
import com.jujin.agent.runtime.tool.ToolRegistry;

/**
 * 工具结果进上下文前必须**有尺寸上限**。
 *
 * <p>缺陷（2026-11-09）：`AgentLoop` 有单轮工具**个数**上限，却没有单条结果的**尺寸**上限。
 * 行情/回测/财报这类工具一次返回几十万字符很正常，一条就能把上下文窗口吃穿 ——
 * 而且失败方式很隐蔽：模型不报错，只是开始"忘掉"前面的指令。
 *
 * <p>与 solon-ai 的 `ToolSanitizerInterceptor` 同一策略：**截断 + 自描述标记**，
 * 让模型知道数据不完整且知道该怎么办（缩小范围重查），而不是让模型以为那就是全部。
 */
class AgentLoopToolClipTest {

    private static Tool bigTool(int chars) {
        return new Tool() {
            @Override public String name() { return "big"; }
            @Override public String description() { return "返回超大文本"; }
            @Override public Sensitivity sensitivity() { return Sensitivity.READ; }
            @Override public Map<String, Object> parametersSchema() {
                return Map.of("type", "object", "properties", Map.of());
            }
            @Override public ToolResult invoke(Map<String, Object> args) throws Exception {
                return ToolResult.ok(invokeText(args));
            }

            private String invokeText(Map<String, Object> args) {
                return "数".repeat(chars);
            }
        };
    }

    /** 一次模型调用就要求工具，然后再给终态。 */
    private static AgentModel modelThatCallsOnceThenStops() {
        return new AgentModel() {
            private int calls;

            @Override public AgentReply next(List<AgentMessage> history, List<ToolSpec> tools) {
                if (calls++ == 0) {
                    return AgentReply.calls(AgentReply.call("c1", "big", Map.of()));
                }
                return AgentReply.finalText("收到");
            }
        };
    }

    @Test
    void oversizedToolResultIsClippedWithMarker() {
        var loop = new AgentLoop();
        var registry = new ToolRegistry().register(bigTool(50_000));

        var outcome = loop.run(modelThatCallsOnceThenStops(), registry, "来点数据");

        var toolMsg = outcome.transcript().stream()
            .filter(m -> m.role() == AgentMessage.Role.TOOL).findFirst().orElseThrow();
        assertTrue(toolMsg.text().length()
                <= AgentLoop.MAX_TOOL_RESULT_CHARS + 200,
            "工具结果必须被截到上限附近，实际 " + toolMsg.text().length());
        assertTrue(toolMsg.text().contains("输出已截断"), "必须带自描述标记");
        assertTrue(toolMsg.text().contains("50000"), "标记里要写原始长度，模型据此判断缺口大小");
    }

    /** 小结果一个字节都不该动（截断不能误伤正常返回）。 */
    @Test
    void smallToolResultIsUntouched() {
        var loop = new AgentLoop();
        var registry = new ToolRegistry().register(bigTool(100));

        var outcome = loop.run(modelThatCallsOnceThenStops(), registry, "来点数据");

        var toolMsg = outcome.transcript().stream()
            .filter(m -> m.role() == AgentMessage.Role.TOOL).findFirst().orElseThrow();
        assertEquals(100, toolMsg.text().length());
        assertFalse(toolMsg.text().contains("截断"));
    }

    /** 边界：正好等于上限时不动，上限 +1 才截。 */
    @Test
    void boundaryIsExact() {
        assertEquals(AgentLoop.MAX_TOOL_RESULT_CHARS,
            AgentLoop.clip("x".repeat(AgentLoop.MAX_TOOL_RESULT_CHARS)).length());
        assertTrue(AgentLoop.clip("x".repeat(AgentLoop.MAX_TOOL_RESULT_CHARS + 1))
            .contains("输出已截断"));
    }

    /** null 结果不能变成 "null" 字面量（旧实现直接拼字符串会这样）。 */
    @Test
    void nullResultBecomesEmptyString() {
        assertEquals("", AgentLoop.clip(null));
    }
}
