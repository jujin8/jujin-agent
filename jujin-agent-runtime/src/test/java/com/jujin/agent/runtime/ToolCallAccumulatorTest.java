package com.jujin.agent.runtime;

import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import com.jujin.agent.runtime.event.ToolCallAccumulator;
import com.jujin.agent.runtime.core.AgentReply;
import com.jujin.agent.runtime.core.AgentToolCall;

/**
 * 流式分片累积 —— 三条反直觉规则的逐条验证。
 *
 * <p>这些用例的价值在于：**没有网络也能验证流式路径的核心正确性**。
 * 分片归并错一次，两个工具的参数就会互相污染，而现象是"工具执行失败"，
 * 排查会一路跑到工具实现里去。
 */
class ToolCallAccumulatorTest {

    private static Map<String, Object> frag(int index, String id, String name, String args) {
        var m = new java.util.LinkedHashMap<String, Object>();
        m.put("index", index);
        if (id != null) m.put("id", id);
        var fn = new java.util.LinkedHashMap<String, Object>();
        if (name != null) fn.put("name", name);
        if (args != null) fn.put("arguments", args);
        if (!fn.isEmpty()) m.put("function", fn);
        return m;
    }

    /** 单个调用被拆成 3 片：id/name 只在首片，arguments 逐片拼接。 */
    @Test
    void singleCall_splitAcrossChunks() {
        var acc = new ToolCallAccumulator();
        acc.accept(frag(0, "call_a", "search_news", "{\"q\":\"茅"));
        acc.accept(frag(0, null, null, "台\""));
        acc.accept(frag(0, null, null, ",\"limit\":5}"));

        var calls = acc.finish();
        assertEquals(1, calls.size());
        assertEquals("call_a", calls.get(0).id());
        assertEquals("search_news", calls.get(0).name());
        assertEquals("茅台", calls.get(0).args().get("q"));
        assertEquals(5, ((Number) calls.get(0).args().get("limit")).intValue());
    }

    /**
     * 并行两个调用、分片交错到达 —— **必须按 index 归并**。
     * 若按到达顺序拼接，两个工具的参数会互相污染。
     */
    @Test
    void parallelCalls_interleavedChunks_areMergedByIndex() {
        var acc = new ToolCallAccumulator();
        acc.accept(frag(0, "c0", "toolA", "{\"x\":"));
        acc.accept(frag(1, "c1", "toolB", "{\"y\":"));
        acc.accept(frag(0, null, null, "1}"));
        acc.accept(frag(1, null, null, "2}"));

        var calls = acc.finish();
        assertEquals(2, calls.size());

        assertEquals("c0", calls.get(0).id());
        assertEquals("toolA", calls.get(0).name());
        assertEquals(1, ((Number) calls.get(0).args().get("x")).intValue());

        assertEquals("c1", calls.get(1).id());
        assertEquals("toolB", calls.get(1).name());
        assertEquals(2, ((Number) calls.get(1).args().get("y")).intValue());
    }

    /** 无参调用：只有 id/name，arguments 为空 —— 不能因为"没有参数分片"就丢掉调用。 */
    @Test
    void noArguments_stillProducesCall() {
        var acc = new ToolCallAccumulator();
        acc.accept(frag(0, "c0", "no_args_tool", null));

        var calls = acc.finish();
        assertEquals(1, calls.size());
        assertEquals("no_args_tool", calls.get(0).name());
        assertTrue(calls.get(0).args().isEmpty());
    }

    /** 参数 JSON 坏了：不丢调用、name 保留 —— 让上层把"参数坏了"作为工具错误回灌。 */
    @Test
    void malformedArguments_keepsCallWithEmptyArgs() {
        var acc = new ToolCallAccumulator();
        acc.accept(frag(0, "c0", "toolA", "{\"x\":1"));
        // 故意缺右括号

        var calls = acc.finish();
        assertEquals(1, calls.size(), "不得静默少一个调用");
        assertEquals("toolA", calls.get(0).name());
        assertTrue(calls.get(0).args().isEmpty());
        assertTrue(acc.rawArguments(0).contains("{\"x\":1"), "原文要留得住（诊断用）");
    }

    /** 无名分片丢弃（无法执行），但不影响其它调用。 */
    @Test
    void fragmentWithoutName_isDroppedOthersKept() {
        var acc = new ToolCallAccumulator();
        acc.accept(frag(0, "c0", null, "{}"));          // 从没给过 name
        acc.accept(frag(1, "c1", "ok_tool", "{\"a\":1}"));

        var calls = acc.finish();
        assertEquals(1, calls.size());
        assertEquals("ok_tool", calls.get(0).name());
    }

    /** id 缺失时用 name#index 兜底，保证 tool 结果仍能对齐。 */
    @Test
    void missingId_fallsBackToNameAndIndex() {
        var acc = new ToolCallAccumulator();
        acc.accept(frag(2, null, "anon", "{}"));

        var calls = acc.finish();
        assertEquals(1, calls.size());
        assertEquals("anon#2", calls.get(0).id());
    }

    @Test
    void emptyChunks_yieldNothing() {
        var acc = new ToolCallAccumulator();
        acc.accept(null);
        assertTrue(acc.isEmpty());
        assertTrue(acc.finish().isEmpty());
    }

    /** 按 index 升序输出（与到达顺序无关），保证提示词/日志稳定。 */
    @Test
    void outputIsOrderedByIndex_notArrival() {
        var acc = new ToolCallAccumulator();
        acc.accept(frag(2, "c2", "third", "{}"));
        acc.accept(frag(0, "c0", "first", "{}"));
        acc.accept(frag(1, "c1", "second", "{}"));

        assertEquals(java.util.List.of("first", "second", "third"),
            acc.finish().stream().map(AgentToolCall::name).toList());
    }
}
