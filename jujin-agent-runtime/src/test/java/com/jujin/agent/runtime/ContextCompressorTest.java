package com.jujin.agent.runtime;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import com.jujin.agent.runtime.context.ContextPolicy;
import com.jujin.agent.runtime.core.AgentReply;
import com.jujin.agent.runtime.core.AgentToolCall;
import com.jujin.agent.runtime.core.AgentMessage;
import com.jujin.agent.runtime.context.ContextCompressor;

/**
 * 轮内上下文压缩 —— 纯函数，所以可以把每条规则钉死。
 *
 * <p>最要紧的两条：**配对不可拆**（assistant(tool_calls) 与它的 tool 结果同生共死）、
 * **正在用的不能动**（最后一条 user 消息、最近 N 组）。这两条错了不会报错，
 * 只会让模型行为变得莫名其妙。
 */
class ContextCompressorTest {

    private static final ContextPolicy POLICY = new ContextPolicy(2_000, 100, 2);

    private static AgentToolCall call(String id, String name) {
        return AgentReply.call(id, name, Map.of("code", "600519"));
    }

    /** 造一组：[assistant(toolCalls) + 每个调用的 tool 结果]，结果正文长 len 字符。 */
    private static List<AgentMessage> group(String id, String toolName, int len) {
        return List.of(
            AgentMessage.assistant("", List.of(call(id, toolName))),
            AgentMessage.tool(id, toolName, "R".repeat(len)));
    }

    private static List<AgentMessage> transcript(int groups, int resultLen) {
        var out = new ArrayList<AgentMessage>();
        out.add(AgentMessage.user("帮我分析 600519"));
        for (int i = 0; i < groups; i++) out.addAll(group("c" + i, "get_quote", resultLen));
        out.add(AgentMessage.user("给结论"));
        return out;
    }

    /** 没到预算：**一条都不动**（返回 null，调用方不替换 transcript）。 */
    @Test
    void underBudgetIsUntouched() {
        assertNull(ContextCompressor.compress(transcript(1, 100), POLICY),
            "没超预算不该产生任何改动");
    }

    /** 第一档：折叠最旧的工具结果，工具名与顺序不变。 */
    @Test
    void foldsOldestToolResultsFirst() {
        // 预算刚够"折叠"而不需要"折组"：6 × 800 = 4800，折完约 2600，预算 3000
        var policy = new ContextPolicy(3_000, 100, 2);
        var r = ContextCompressor.compress(transcript(6, 800), policy);

        assertNotNull(r);
        assertTrue(r.compressed());
        assertEquals(1, r.stage(), "先只动用最便宜的那档: " + r);
        assertTrue(r.after() < r.before());
        // 保护段（最后 2 组 + 最后一条 user）里的结果必须原样
        var lastTools = r.messages().stream()
            .filter(m -> m.role() == AgentMessage.Role.TOOL).toList();
        assertTrue(lastTools.get(lastTools.size() - 1).text().startsWith("R"),
            "最近一组的结果不该被折叠");
        // 折叠后的正文里有原始长度（可追溯）
        assertTrue(r.messages().stream().anyMatch(m -> m.text() != null
            && m.text().contains("已折叠") && m.text().contains("800")));
    }

    /** 第二/三档之后仍然保持 tool_calls 与 tool 结果配对。 */
    @Test
    void toolPairsAreNeverSplit() {
        var msgs = transcript(10, 900);
        var r = ContextCompressor.compress(msgs, POLICY);
        assertNotNull(r);
        assertPairsIntact(r.messages());
    }

    @Test
    void pairsStayIntactWhenGroupsAreDropped() {
        // 组数够多：折叠成一行之后仍然超预算，必须真的丢组（第 3 档）
        var deep = new ContextPolicy(1_000, 60, 1);
        var r = ContextCompressor.compress(transcript(30, 900), deep);
        assertNotNull(r);
        assertTrue(r.compressedTurns() > 0, "预算这么小应该要丢组: " + r);
        assertPairsIntact(r.messages());
    }

    /** 最后一条 user 消息永不被丢弃/折叠（哪怕预算小到要连丢好几组）。 */
    @Test
    void lastUserMessageSurvives() {
        var deep = new ContextPolicy(1_000, 60, 0);
        var r = ContextCompressor.compress(transcript(30, 900), deep);
        assertNotNull(r);
        assertTrue(r.messages().stream().anyMatch(m ->
            m.role() == AgentMessage.Role.USER && "给结论".equals(m.text())),
            "用户最后问的那句必须还在: " + r.messages());
    }

    /** 压不下来时如实报告（调用方据此显式失败，而不是带着残缺信息跑）。 */
    @Test
    void reportsWhenStillOverBudget() {
        // 只有一条巨大的 user 消息：折叠不了、也不能丢
        var msgs = List.of(AgentMessage.user("X".repeat(5_000)));
        var policy = new ContextPolicy(1_000, 100, 2);
        var r = ContextCompressor.compress(msgs, policy);

        assertNotNull(r);
        assertTrue(r.stillOver(1_000), "压不动时必须明说");
        assertEquals(5_000, r.after());
    }

    /** 同样的输入永远得到同样的输出（排查时不能"这次压得出来下次压不出来"）。 */
    @Test
    void compressionIsDeterministic() {
        var a = ContextCompressor.compress(transcript(8, 700), POLICY);
        var b = ContextCompressor.compress(transcript(8, 700), POLICY);

        assertEquals(a.after(), b.after());
        assertEquals(a.foldedTools(), b.foldedTools());
        assertEquals(a.compressedTurns(), b.compressedTurns());
        assertEquals(texts(a.messages()), texts(b.messages()));
    }

    /** 预算按窗口推导：窗口大的模型预算也跟着大，但有配置上限挡着。 */
    @Test
    void budgetIsBoundedByBothWindowAndConfig() {
        // 128k 窗口：0.6 × 128000 − 16384 − 系统提示 ≈ 6 万，配置 12 万 → 取窗口
        int small = ContextPolicy.resolveMaxChars(120_000, 128_000, 16_384, 60);
        assertTrue(small < 120_000, "窗口小就该被窗口限制: " + small);
        assertTrue(small > 50_000);

        // 1M 窗口：窗口不再限制，配置说了算
        assertEquals(120_000, ContextPolicy.resolveMaxChars(120_000, 1_000_000, 16_384, 60),
            "窗口足够大时，成本/质量主线（配置）才是上限");

        // 未声明窗口：按 128k 兜底，不能无限大
        assertTrue(ContextPolicy.resolveMaxChars(Integer.MAX_VALUE, 0, 0, 0) <= 76_800);
    }

    // ── 辅助 ────────────────────────────────────────────────

    private static void assertPairsIntact(List<AgentMessage> msgs) {
        var open = new java.util.HashSet<String>();
        for (var m : msgs) {
            if (m.role() == AgentMessage.Role.ASSISTANT) {
                for (var c : m.toolCalls()) open.add(c.id());
            } else if (m.role() == AgentMessage.Role.TOOL) {
                assertTrue(open.remove(m.toolCallId()),
                    "tool 结果 " + m.toolCallId() + " 找不到配对的 tool_calls —— 配对被拆了");
            }
        }
        assertTrue(open.isEmpty(), "有 tool_calls 没有结果: " + open);
    }

    private static List<String> texts(List<AgentMessage> msgs) {
        return msgs.stream().map(m -> String.valueOf(m.text())).toList();
    }
}
