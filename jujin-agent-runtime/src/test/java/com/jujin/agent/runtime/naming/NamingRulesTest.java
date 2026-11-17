package com.jujin.agent.runtime.naming;

import com.jujin.agent.runtime.tool.ToolResult;
import com.jujin.agent.runtime.tool.Tool;
import com.jujin.agent.runtime.tool.ToolRegistry;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 命名约定必须在注册边界生效，否则驼峰会悄无声息地进入模型工具面。 */
class NamingRulesTest {

    @Test
    void acceptsLowerSnakeToolNames() {
        assertDoesNotThrow(() -> NamingRules.requireToolName("search_news"));
        assertDoesNotThrow(() -> NamingRules.requireToolName("get_market_data"));
        assertDoesNotThrow(() -> NamingRules.requireToolName("a"));
        assertDoesNotThrow(() -> NamingRules.requireToolName("a1_b2"));
    }

    @Test
    void rejectsCamelCaseAndOtherInvalidToolNames() {
        assertInvalidTool("searchNews");
        assertInvalidTool("SearchNews");
        assertInvalidTool("search-news");
        assertInvalidTool("search__news");
        assertInvalidTool("search_");
        assertInvalidTool("_search");
        assertInvalidTool("1search");
    }

    @Test
    void rejectsRedundantToolPrefix() {
        assertInvalidTool("tool_search");
        assertInvalidTool("tool_get_market_data");
    }

    @Test
    void rejectsOverlongToolName() {
        assertInvalidTool("a" + "b".repeat(NamingRules.MAX_LENGTH));
    }

    @Test
    void toolRegistryRejectsInvalidNameBeforeRegistering() {
        var registry = new ToolRegistry();
        var error = assertThrows(IllegalArgumentException.class,
            () -> registry.register(fakeTool("searchNews")));
        assertTrue(error.getMessage().contains("searchNews"));
        assertTrue(registry.names().isEmpty(), "非法名字不能留下半注册状态");
    }

    @Test
    void acceptsRoleWithCategoryPrefix() {
        assertDoesNotThrow(() -> NamingRules.requireRoleName("analyst_technical"));
        assertDoesNotThrow(() -> NamingRules.requireRoleName("analyst_fundamentals"));
        assertDoesNotThrow(() -> NamingRules.requireRoleName("risk_aggressive"));
    }

    @Test
    void rejectsCamelCaseOrPrefixlessRole() {
        assertThrows(IllegalArgumentException.class,
            () -> NamingRules.requireRoleName("roleMarket"));
        assertThrows(IllegalArgumentException.class,
            () -> NamingRules.requireRoleName("pm"));
        assertThrows(IllegalArgumentException.class,
            () -> NamingRules.requireRoleName("role_"));
    }

    private static void assertInvalidTool(String name) {
        var error = assertThrows(IllegalArgumentException.class,
            () -> NamingRules.requireToolName(name));
        assertTrue(error.getMessage().contains(name), "错误信息必须指出具体名字: " + error.getMessage());
    }

    private static Tool fakeTool(String name) {
        return new Tool() {
            @Override public String name() { return name; }
            @Override public String description() { return "测试工具"; }
            @Override public Map<String, Object> parametersSchema() {
                return Map.of("type", "object", "properties", Map.of(), "required", List.of());
            }
            @Override public ToolResult invoke(Map<String, Object> args) {
                return ToolResult.ok("ok");
            }
        };
    }
}
