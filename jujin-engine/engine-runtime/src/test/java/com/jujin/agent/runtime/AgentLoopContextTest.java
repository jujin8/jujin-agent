package com.jujin.agent.runtime;

import org.junit.jupiter.api.Test;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import com.jujin.agent.runtime.tool.Tool;
import com.jujin.agent.runtime.tool.ToolResult;
import com.jujin.agent.runtime.core.ToolSpec;
import com.jujin.agent.runtime.core.AgentEvent;
import com.jujin.agent.runtime.core.AgentModel;
import com.jujin.agent.runtime.core.AgentMessage;
import com.jujin.agent.runtime.core.AgentToolCall;
import com.jujin.agent.runtime.core.AgentReply;
import com.jujin.agent.runtime.context.ContextPolicy;
import com.jujin.agent.runtime.loop.AgentLoop;
import com.jujin.agent.runtime.event.EventProtocol;
import com.jujin.agent.runtime.tool.ToolRegistry;
import com.jujin.agent.runtime.tool.ToolGate;
import com.jujin.agent.runtime.event.SessionEventNormalizer;
import com.jujin.agent.runtime.core.StopReason;

/**
 * 循环里的上下文压缩：**什么时候压、压了要说话、压不下要显式失败**。
 */
class AgentLoopContextTest {

    private static final class ScriptedModel implements AgentModel {
        private final Deque<AgentReply> script = new ArrayDeque<>();
        final List<Integer> seenSizes = new ArrayList<>();
        private final long window;
        private final int resultChars;

        ScriptedModel(long window, int resultChars) {
            this.window = window;
            this.resultChars = resultChars;
        }

        ScriptedModel then(AgentReply t) { script.add(t); return this; }

        @Override public long contextWindowTokens() { return window; }

        @Override public AgentReply next(List<AgentMessage> history, List<ToolSpec> tools) {
            seenSizes.add(history.stream().mapToInt(m -> m.text() == null ? 0 : m.text().length()).sum());
            return script.isEmpty() ? AgentReply.finalText("（剧本用尽）") : script.poll();
        }
    }

    /** 一个返回超长结果的工具 —— 模拟"查财报返回一坨 JSON"。 */
    private static Tool bigTool(int chars) {
        return new Tool() {
            @Override public String name() { return "big"; }
            @Override public String description() { return "big"; }
            @Override public Map<String, Object> parametersSchema() {
                return Map.of("type", "object", "properties", Map.of());
            }
            @Override public ToolResult invoke(Map<String, Object> args) throws Exception {
                return ToolResult.ok(invokeText(args));
            }

            private String invokeText(Map<String, Object> args) { return "X".repeat(chars); }
        };
    }

    private static List<AgentEvent> run(ContextPolicy policy, int tools, int resultChars) {
        var seen = new ArrayList<AgentEvent>();
        var reg = new ToolRegistry().register(bigTool(resultChars));
        // 每轮调一个工具，共 tools 轮，最后收尾
        var model = new ScriptedModel(0, resultChars);
        for (int i = 0; i < tools; i++) {
            model.then(AgentReply.calls(AgentReply.call("c" + i, "big", Map.of())));
        }
        model.then(AgentReply.finalText("结论"));
        // 工具结果会被 8000 字符的上限截断，所以 resultChars 要够大才看得出效果
        new AgentLoop(tools + 2, 4, seen::add, ToolGate.permissive(), policy)
            .run(model, reg, List.of(), "查一下");
        return seen;
    }

    /** 超预算就压缩，并且**必须留事件**（否则"模型为什么忘了"无从查起）。 */
    @Test
    void compressionEmitsAnEvent() {
        // 预算 1.5 万：前两轮放得下，第三轮起需要折叠最旧的那组
        var events = run(new ContextPolicy(15_000, 200, 2), 4, 6_000);

        var compacted = events.stream().filter(e -> e instanceof AgentEvent.ContextCompressed)
            .map(e -> (AgentEvent.ContextCompressed) e).toList();
        assertFalse(compacted.isEmpty(), "超预算必须压缩并留下事件，实际事件: "
            + events.stream().map(e -> e.getClass().getSimpleName()).toList());
        var c = compacted.get(0);
        assertTrue(c.before() > c.after(), "压完应该更小: " + c);
        assertTrue(c.stage() >= 1);
        assertTrue(compacted.stream().allMatch(x -> x.foldedTools() + x.foldedTurns() + x.compressedTurns() > 0),
            "报了压缩就该有实际动作");
    }

    /** 没超预算时一条都不该动（事件也不该有）。 */
    @Test
    void underBudgetNoEventNoChange() {
        var events = run(new ContextPolicy(200_000, 200, 2), 2, 1_000);
        assertTrue(events.stream().noneMatch(e -> e instanceof AgentEvent.ContextCompressed));
    }

    /** 压不下来：以 CONTEXT_OVERFLOW 显式结束，而不是带着残缺信息继续。 */
    @Test
    void overflowEndsTheTurnExplicitly() {
        var seen = new ArrayList<AgentEvent>();
        var reg = new ToolRegistry().register(bigTool(200));
        var model = new ScriptedModel(0, 200);
        // **不可折叠的部分**：assistant 的正文（折叠只作用于工具结果）。
        // 每轮 2000 字 + 保持最近 2 组 ⇒ 保护段自己就超过 3000，压缩无从下手。
        for (int i = 0; i < 4; i++) {
            model.then(new AgentReply(
                List.of(AgentReply.call("c" + i, "big", Map.of())),
                List.of(new com.jujin.agent.runtime.core.AgentContentBlock.Text("Z".repeat(2_000))),
                com.jujin.agent.runtime.core.ModelStopReason.TOOL_USE,
                com.jujin.agent.runtime.core.ModelUsage.empty()));
        }
        var outcome = new AgentLoop(10, 4, seen::add, ToolGate.permissive(),
            new ContextPolicy(3_000, 60, 2)).run(model, reg, List.of(), "查");

        assertEquals(StopReason.CONTEXT_OVERFLOW, outcome.stop(), "实际事件: " + seen);
        assertNotNull(outcome.error(), "必须给出可读原因");
        assertTrue(outcome.error().contains("上下文"));
        var fin = seen.stream().filter(e -> e instanceof AgentEvent.Finished)
            .map(e -> (AgentEvent.Finished) e).toList();
        assertEquals(1, fin.size(), "finished 仍要恰好一次");
        assertEquals(StopReason.CONTEXT_OVERFLOW, fin.get(0).reason());
    }

    /** 事件流在压缩之后仍然自洽（配对被拆会在这里暴露）。 */
    @Test
    void streamStaysConsistentAfterCompression() {
        var events = run(new ContextPolicy(15_000, 200, 2), 5, 6_000);
        var envelopes = new ArrayList<EventProtocol.Envelope>();
        long seq = 0;
        for (var e : events) {
            envelopes.add(new EventProtocol.Envelope(EventProtocol.VERSION, ++seq,
                EventProtocol.typeOf(e), seq, EventProtocol.dataOf(e)));
        }
        var violations = SessionEventNormalizer.scan(envelopes);
        assertTrue(violations.isEmpty(), "实际: " + violations);
    }

    /** 预算按窗口推导，进而影响循环：小窗口模型更早触发压缩。 */
    @Test
    void budgetFollowsTheDeclaredWindow() {
        int with1M = ContextPolicy.resolveMaxChars(120_000, 1_000_000, 16_384, 60);
        int with128k = ContextPolicy.resolveMaxChars(120_000, 128_000, 16_384, 60);
        assertTrue(with128k < with1M, "小窗口必须更早开始压缩: 128k=" + with128k + " 1M=" + with1M);
        assertEquals(120_000, with1M, "大窗口时由配置（成本）说了算");
    }
    /** 压缩器自身抛异常：显式以 COMPACT_ERROR 结束，不能把超预算上下文原样发出去。 */
    @Test
    void compressionFailureEndsExplicitly() {
        var seen = new ArrayList<AgentEvent>();
        AgentModel model = (history, tools) -> {
            throw new AssertionError("压缩失败后不应调用模型");
        };
        // 非法 tool_calls 元素让压缩器在 chars() 里抛异常（不依赖真实模型/工具）。
        var broken = new AgentMessage(AgentMessage.Role.ASSISTANT, "x", null, null,
            java.util.Arrays.asList((AgentToolCall) null));
        var outcome = new AgentLoop(4, 2, seen::add, ToolGate.permissive(),
            new ContextPolicy(3_000, 60, 2))
            .run(model, new ToolRegistry(), java.util.List.of(broken), "查");

        assertEquals(StopReason.COMPACT_ERROR, outcome.stop(), "实际事件: " + seen);
        assertNotNull(outcome.error());
        assertTrue(outcome.error().contains("压缩失败"), outcome.error());
        assertEquals(1, seen.stream().filter(e -> e instanceof AgentEvent.Finished).count());
        assertEquals(StopReason.COMPACT_ERROR,
            ((AgentEvent.Finished) seen.get(seen.size() - 1)).reason());
    }

}
