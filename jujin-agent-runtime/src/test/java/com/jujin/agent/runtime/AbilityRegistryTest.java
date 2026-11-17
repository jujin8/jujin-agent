package com.jujin.agent.runtime;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import com.jujin.agent.runtime.tool.UnknownToolException;
import com.jujin.agent.runtime.tool.Tool;
import com.jujin.agent.runtime.tool.ToolResult;
import com.jujin.agent.runtime.tool.ToolRegistry;
import com.jujin.agent.runtime.core.ToolSpec;

/**
 * 注册表的纪律 —— 每一条都是"旧形态会静默失效"的那个点。
 *
 * <p>旧形态（{@code static List<Tool>} + {@code if/else if}）的问题不是难写，而是
 * **错了不报错**：改名只改一处 → 落进 else → "Unknown tool"；重名 → 先注册的赢；
 * 缺参数 → 进实现才炸。这里逐条钉死。
 */
class ToolRegistryTest {

    private static Tool ability(String name, String result) {
        return new Tool() {
            @Override public String name() { return name; }
            @Override public String description() { return name + " 用途"; }
            @Override public Map<String, Object> parametersSchema() {
                return Map.of("type", "object",
                    "properties", Map.of("q", Map.of("type", "string")),
                    "required", List.of("q"));
            }
            @Override public ToolResult invoke(Map<String, Object> args) throws Exception {
                return ToolResult.ok(invokeText(args));
            }

            private String invokeText(Map<String, Object> args) { return result; }
        };
    }

    @Test
    void specsAndInvokeComeFromTheSameSet() {
        var reg = new ToolRegistry().registerAll(List.of(
            ability("search_news", "news"), ability("get_fund_flow", "flow")));

        assertEquals(List.of("search_news", "get_fund_flow"),
            reg.specs().stream().map(ToolSpec::name).toList(), "声明顺序 = 注册顺序");
        assertEquals("news", reg.invoke("search_news", Map.of("q", "x")).text());
        assertEquals("flow", reg.invoke("get_fund_flow", Map.of("q", "y")).text());
    }

    /** 重名必须失败：静默覆盖会让"调错工具"变成"调到了另一个工具"。 */
    @Test
    void duplicateName_isRejected() {
        var reg = new ToolRegistry().register(ability("dup", "a"));
        var e = assertThrows(IllegalStateException.class, () -> reg.register(ability("dup", "b")));
        assertTrue(e.getMessage().contains("dup"));
        assertEquals("a", reg.invoke("dup", Map.of("q", "1")).text(), "先注册的必须保持不变");
    }

    /** 未知工具的错误必须带可用名单 —— 否则模型会重试同一个错名字。 */
    @Test
    void unknownTool_listsAvailableNames() {
        var reg = new ToolRegistry().registerAll(List.of(
            ability("search_news", "n"), ability("deepen_data", "d")));

        var e = assertThrows(UnknownToolException.class,
            () -> reg.invoke("searchNwes", Map.of("q", "typo")));   // 故意拼错

        assertEquals("searchNwes", e.requested());
        assertTrue(e.getMessage().contains("search_news"), "必须列出可用名字: " + e.getMessage());
        assertTrue(e.getMessage().contains("deepen_data"));
        assertEquals(List.of("search_news", "deepen_data"), List.copyOf(e.available()));
    }

    /** 缺必填参数在进实现前就被拒，并指明缺哪个。 */
    @Test
    void missingRequiredArg_isRejectedBeforeInvocation() {
        var reg = new ToolRegistry().register(ability("needs_q", "ok"));

        var e = assertThrows(ToolRegistry.MissingToolArgsException.class,
            () -> reg.invoke("needs_q", Map.of()));
        assertEquals(List.of("q"), e.missing());
        assertThrows(ToolRegistry.MissingToolArgsException.class,
            () -> reg.invoke("needs_q", Map.of("q", "   ")), "空白值视为缺失");
    }

    /** 工具自身失败保留原文，不伪装成"未知工具"。 */
    @Test
    void abilityFailure_keepsOriginalMessage() {
        var reg = new ToolRegistry().register(new Tool() {
            @Override public String name() { return "boom"; }
            @Override public String description() { return "总是失败"; }
            @Override public Map<String, Object> parametersSchema() { return Map.of("type", "object"); }
            @Override public ToolResult invoke(Map<String, Object> args) throws Exception {
                return ToolResult.ok(invokeText(args));
            }

            private String invokeText(Map<String, Object> args) {
                throw new IllegalStateException("上游 503");
            }
        });

        var e = assertThrows(ToolRegistry.ToolFailedException.class,
            () -> reg.invoke("boom", Map.of()));
        assertTrue(e.getMessage().contains("boom"));
        assertTrue(e.getMessage().contains("上游 503"), "必须保留原始失败原因: " + e.getMessage());
        assertFalse(e.getMessage().contains("Unknown"), "不得与未知工具混同");
    }

    @Test
    void blankName_isRejectedAtRegistration() {
        assertThrows(IllegalArgumentException.class, () -> new ToolRegistry().register(new Tool() {
            @Override public String name() { return "  "; }
            @Override public String description() { return ""; }
            @Override public Map<String, Object> parametersSchema() { return Map.of(); }
            @Override public ToolResult invoke(Map<String, Object> args) throws Exception {
                return ToolResult.ok(invokeText(args));
            }

            private String invokeText(Map<String, Object> args) { return ""; }
        }));
    }
}
