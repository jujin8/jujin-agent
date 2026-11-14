package com.jujin.agent.runtime;

import org.junit.jupiter.api.Test;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import com.jujin.agent.runtime.tool.ToolRegistry;
import com.jujin.agent.runtime.core.ToolSpec;
import com.jujin.agent.runtime.core.AgentEvent;
import com.jujin.agent.runtime.loop.AgentLoop;
import com.jujin.agent.runtime.core.AgentModel;
import com.jujin.agent.runtime.core.SteerNote;
import com.jujin.agent.runtime.core.AgentMessage;
import com.jujin.agent.runtime.core.AgentReply;
import com.jujin.agent.runtime.tool.Tool;
import com.jujin.agent.runtime.tool.ToolResult;
import com.jujin.agent.runtime.event.EventProtocol;
import com.jujin.agent.runtime.core.StopReason;
import com.jujin.agent.runtime.event.SessionEventNormalizer;

/**
 * 运行中补充（STEER）：**注入点、顺序、与停止的优先级**。
 *
 * <p>注入点只有一处 —— 每轮顶部、{@code model.next(...)} 之前。这个位置是关键：
 * 上一批工具结果已经全部进 transcript，所以不会出现 user 消息插进
 * tool_calls / tool_result 之间把配对打坏的形态（solon-ai 为此专门写了守卫）。
 */
class AgentLoopSteerTest {

    private static final class ScriptedModel implements AgentModel {
        private final Deque<AgentReply> script = new ArrayDeque<>();
        final List<List<AgentMessage>> seen = new ArrayList<>();

        ScriptedModel then(AgentReply t) { script.add(t); return this; }

        @Override public AgentReply next(List<AgentMessage> history, List<ToolSpec> tools) {
            seen.add(List.copyOf(history));
            return script.isEmpty() ? AgentReply.finalText("（剧本用尽）") : script.poll();
        }
    }

    private static Tool tool(String name) {
        return new Tool() {
            @Override public String name() { return name; }
            @Override public String description() { return name; }
            @Override public Map<String, Object> parametersSchema() {
                return Map.of("type", "object", "properties", Map.of());
            }
            @Override public ToolResult invoke(Map<String, Object> args) throws Exception {
                return ToolResult.ok(invokeText(args));
            }

            private String invokeText(Map<String, Object> args) { return "ok"; }
        };
    }

    /**
     * 按真实时序给补充：**第一次取样为空**（那时用户还没来得及说话），之后一次性给全部。
     *
     * <p>用"第一次为空"来模拟现实很重要 —— 否则测到的是"启动前就有补充"这种
     * 生产里不存在的情形，反而掩盖了注入点是否真的在第二轮。
     */
    private static AgentLoop.SteerFeed feed(List<SteerNote> notes) {
        var first = new boolean[] { true };
        return () -> {
            if (first[0]) {
                first[0] = false;
                return List.of();
            }
            return List.copyOf(notes);
        };
    }

    private static List<AgentEvent> collect(AgentModel model, ToolRegistry reg, int maxTurns,
                                            AgentLoop.SteerFeed steer) {
        var seen = new ArrayList<AgentEvent>();
        new AgentLoop(maxTurns, AgentLoop.DEFAULT_MAX_TOOL_CALLS_PER_TURN, seen::add)
            .run(model, reg, List.of(), "原始需求", () -> false, steer);
        return seen;
    }

    /** 补充在下一次模型调用前进入上下文，且带前缀。 */
    @Test
    void steerIsInjectedBeforeTheNextModelCall() {
        // 第一轮要工具 → 第二轮才能看到补充
        var reg = new ToolRegistry().register(tool("t"));
        var model = new ScriptedModel()
            .then(AgentReply.calls(AgentReply.call("c1", "t", Map.of())))
            .then(AgentReply.finalText("综合结论"));

        var events = collect(model, reg, 5,
            feed(List.of(new SteerNote("st-1", "另外把 2021 年也带上"))));

        assertEquals(2, model.seen.size());
        // 第一轮看不到（补充是这一轮跑起来之后才有的等价情形：feed 只在轮顶取）
        assertTrue(model.seen.get(0).stream().noneMatch(m -> hasText(m, "2021")),
            "第一次模型调用时补充还没被取走");
        // 第二轮的上下文里有，且带前缀
        var injected = model.seen.get(1).stream()
            .filter(m -> hasText(m, "2021")).toList();
        assertEquals(1, injected.size(), "第二轮的上下文里应有且只有一条:" + model.seen.get(1));
        assertTrue(injected.get(0).text().startsWith(AgentLoop.STEER_PREFIX),
            "要有前缀让模型认出这是中途补充");

        var applied = events.stream().filter(e -> e instanceof AgentEvent.SteerApplied)
            .map(e -> (AgentEvent.SteerApplied) e).toList();
        assertEquals(1, applied.size());
        assertEquals("st-1", applied.get(0).steerId());
        assertEquals(2, applied.get(0).turn(), "报告的是注入时所在的轮");
    }

    /** 一次投多条：按到达顺序注入，一条不少。 */
    @Test
    void multipleSteersKeepOrder() {
        var reg = new ToolRegistry().register(tool("t"));
        var model = new ScriptedModel()
            .then(AgentReply.calls(AgentReply.call("c1", "t", Map.of())))
            .then(AgentReply.finalText("好"));

        collect(model, reg, 5, feed(List.of(
            new SteerNote("st-1", "第一条补充"),
            new SteerNote("st-2", "第二条补充"))));

        var second = model.seen.get(1);
        int i1 = indexOf(second, "第一条补充");
        int i2 = indexOf(second, "第二条补充");
        assertTrue(i1 > 0 && i2 > i1, "顺序必须保持：" + second);
    }

    /** 补充不能把事件流搞成两个 finished / 悬空事件。 */
    @Test
    void steerKeepsTheStreamConsistent() {
        var reg = new ToolRegistry().register(tool("t"));
        var model = new ScriptedModel()
            .then(AgentReply.calls(AgentReply.call("c1", "t", Map.of())))
            .then(AgentReply.finalText("好"));

        var events = collect(model, reg, 5, feed(List.of(new SteerNote("st-1", "补充"))));
        var violations = SessionEventNormalizer.scan(envelopes(events));
        assertTrue(violations.isEmpty(), "实际: " + violations);
    }

    /** 已停止时：补充不该被注入（这一轮都要结束了），事件流仍自洽。 */
    @Test
    void cancelledWinsOverSteer() {
        var reg = new ToolRegistry().register(tool("t"));
        var model = new ScriptedModel().then(AgentReply.calls(AgentReply.call("c1", "t", Map.of())));
        var seen = new ArrayList<AgentEvent>();
        var notes = new ArrayDeque<>(List.of(new SteerNote("st-1", "补充")));

        var outcome = new AgentLoop(5, 5, seen::add).run(model, reg, List.of(), "需求",
            () -> true, () -> notes.isEmpty() ? List.of() : List.of(notes.poll()));

        assertEquals(StopReason.ABORTED, outcome.stop());
        assertEquals(1, notes.size(), "补充没被取走（停止优先）");
        assertTrue(seen.stream().noneMatch(e -> e instanceof AgentEvent.SteerApplied));
    }

    /** 没有补充时行为一字不变。 */
    @Test
    void noSteerMeansNoChange() {
        var model = new ScriptedModel().then(AgentReply.finalText("答"));
        var events = collect(model, new ToolRegistry(), 5, AgentLoop.NO_STEER);
        assertTrue(events.stream().noneMatch(e -> e instanceof AgentEvent.SteerApplied));
    }

    /** 工具消息的正文可能为 null（只有 toolCallId + 结果），判空后再找。 */
    private static boolean hasText(AgentMessage m, String needle) {
        return m.text() != null && m.text().contains(needle);
    }

    private static int indexOf(List<AgentMessage> msgs, String needle) {
        for (int i = 0; i < msgs.size(); i++) {
            if (msgs.get(i).text() != null && msgs.get(i).text().contains(needle)) return i;
        }
        return -1;
    }

    private static List<EventProtocol.Envelope> envelopes(List<AgentEvent> events) {
        long seq = 0;
        var out = new ArrayList<EventProtocol.Envelope>();
        for (var e : events) {
            out.add(new EventProtocol.Envelope(EventProtocol.VERSION, ++seq,
                EventProtocol.typeOf(e), seq, EventProtocol.dataOf(e)));
        }
        return out;
    }
}
