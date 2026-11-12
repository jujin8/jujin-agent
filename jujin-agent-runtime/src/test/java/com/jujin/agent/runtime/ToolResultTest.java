package com.jujin.agent.runtime;

import com.jujin.agent.runtime.core.ToolStatus;
import com.jujin.agent.runtime.tool.Tool;
import com.jujin.agent.runtime.tool.ToolResult;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** 文本工具包成 OK；partial/failed 的计数可读。 */
class ToolResultTest {

    @Test
    void textInvokeWrapsAsOk() throws Exception {
        var tool = new Tool() {
            @Override public String name() { return "legacy"; }
            @Override public String description() { return "legacy"; }
            @Override public Map<String, Object> parametersSchema() {
                return Map.of("type", "object");
            }
            @Override public ToolResult invoke(Map<String, Object> args) throws Exception {
                return ToolResult.ok(invokeText(args));
            }

            private String invokeText(Map<String, Object> args) { return "结果"; }
        };

        var r = tool.invoke(Map.of());
        assertEquals(ToolStatus.OK, r.status());
        assertEquals("结果", r.text());
        assertEquals(1, r.succeeded());
        assertEquals(0, r.failed());
        assertTrue(r.executed());
    }

    @Test
    void partialCarriesCountsAndIsStillExecuted() {
        var r = ToolResult.partial("2 成功 / 1 失败", 2, 1);
        assertEquals(ToolStatus.PARTIAL, r.status());
        assertEquals(2, r.succeeded());
        assertEquals(1, r.failed());
        assertTrue(r.executed());
    }

    @Test
    void countsInfersStatus() {
        assertEquals(ToolStatus.OK, ToolResult.counts("all", 3, 0).status());
        assertEquals(ToolStatus.PARTIAL, ToolResult.counts("mixed", 2, 1).status());
        assertEquals(ToolStatus.FAILED, ToolResult.counts("none", 0, 3).status());
        assertEquals(ToolStatus.OK, ToolResult.counts("nothing", 0, 0).status());
        assertEquals(2, ToolResult.counts("mixed", 2, 1).succeeded());
        assertEquals(1, ToolResult.counts("mixed", 2, 1).failed());
    }

    @Test
    void failedAndApprovalAreNotExecuted() {
        assertFalse(ToolResult.failed("上游 503").executed());
        assertFalse(ToolResult.needsApproval("等确认").executed());
        assertFalse(ToolResult.denied("策略拒绝").executed());
        assertEquals(0, ToolResult.needsApproval("x").failed());
        assertEquals(1, ToolResult.failed("x").failed());
    }

    @Test
    void nullTextAndNegativeCountsAreNormalized() {
        var r = new ToolResult(ToolStatus.OK, null, -1, -2, null);
        assertEquals("", r.text());
        assertEquals(0, r.succeeded());
        assertEquals(0, r.failed());
    }
}
