package com.jujin.agent.effects;

import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import com.jujin.agent.runtime.tool.Tool;
import com.jujin.agent.runtime.tool.ToolResult;
import com.jujin.agent.runtime.core.Sensitivity;

/**
 * 工具的**默认值必须 fail-closed**。
 *
 * <p>默认值只在"作者忘了写"时生效——也就是说，它决定的是**疏忽的后果**。
 * 曾经 `sensitivity()` 默认 `READ`（免审批），理由写的是"强制作者显式声明"，
 * 但真正的效果是：新工具一行不写就拿到了免审批。忘声明的后果必须是"多问一句"，
 * 不能是"该审批的悄悄放行"。
 */
class ToolDefaultsTest {

    /** 什么也不声明的工具 —— 模拟"新加的工具忘了写副作用"。 */
    private static final class Bare implements Tool {
        @Override public String name() { return "bare"; }
        @Override public String description() { return "没有声明任何元信息"; }
        @Override public Map<String, Object> parametersSchema() {
            return Map.of("type", "object", "properties", Map.of());
        }
        @Override public ToolResult invoke(Map<String, Object> args) { return ToolResult.ok("ok"); }
    }

    @Test
    void undeclaredSensitivityFallsBackToWrite() {
        assertEquals(Sensitivity.WRITE, new Bare().sensitivity(),
            "忘声明 = 按写操作处理（会问、无人值守时拒绝），不是按只读放行");
        assertEquals(Sensitivity.WRITE, new Bare().spec().sensitivity(),
            "spec() 是模型与审批看到的快照，必须与工具本身一致");
    }

    @Test
    void undeclaredToolIsNotAllowedUnderUnattended() {
        assertEquals(com.jujin.agent.runtime.tool.ToolGate.Decision.DENY,
            ApprovalPolicy.unattended(java.util.Set.of()).decide(new Bare().spec()),
            "无人值守下没人能回答审批，未声明成只读的工具必须被拒绝");
    }

    /** 反例：显式声明只读的工具照常放行。 */
    @Test
    void declaredReadToolPassesUnattended() {
        Tool read = new Tool() {
            @Override public String name() { return "quote"; }
            @Override public String description() { return "查行情"; }
            @Override public Sensitivity sensitivity() { return Sensitivity.READ; }
            @Override public Map<String, Object> parametersSchema() {
                return Map.of("type", "object", "properties", Map.of());
            }
            @Override public ToolResult invoke(Map<String, Object> args) throws Exception {
                return ToolResult.ok(invokeText(args));
            }

            private String invokeText(Map<String, Object> args) { return "ok"; }
        };
        assertEquals(com.jujin.agent.runtime.tool.ToolGate.Decision.ALLOW,
            ApprovalPolicy.unattended(java.util.Set.of()).decide(read.spec()));
    }
}
