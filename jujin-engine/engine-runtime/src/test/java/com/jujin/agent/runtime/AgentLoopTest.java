package com.jujin.agent.runtime;

import org.junit.jupiter.api.Test;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import com.jujin.agent.runtime.core.AgentMessage;
import com.jujin.agent.runtime.core.AgentReply;
import com.jujin.agent.runtime.core.AgentToolCall;
import com.jujin.agent.runtime.tool.Tool;
import com.jujin.agent.runtime.core.ToolSpec;
import com.jujin.agent.runtime.core.AgentModel;
import com.jujin.agent.runtime.core.AgentEvent;
import com.jujin.agent.runtime.loop.AgentLoop;
import com.jujin.agent.runtime.tool.ToolRegistry;
import com.jujin.agent.runtime.tool.ToolResult;
import com.jujin.agent.runtime.tool.ToolGate;
import com.jujin.agent.runtime.core.ToolStatus;
import com.jujin.agent.runtime.core.StopReason;
import com.jujin.agent.runtime.core.ModelStopReason;
import com.jujin.agent.runtime.core.AgentCitation;
import com.jujin.agent.runtime.core.AgentContentBlock;

/**
 * 循环语义的离线验证 —— 不需要网络、不需要真模型。
 *
 * <p>这一层能测，是因为循环只依赖 {@link AgentModel} 端口。每条用例对准一个
 * "旧形态会静默出错"的点：对齐、回灌、上限、失败不吞。
 */
class AgentLoopTest {

    /** 剧本模型：按预设顺序回放，并记录每次收到的历史长度（用于断言回灌）。 */
    private static final class ScriptedModel implements AgentModel {
        private final Deque<AgentReply> script = new ArrayDeque<>();
        private final List<List<AgentMessage>> seen = new ArrayList<>();
        private final List<List<ToolSpec>> seenTools = new ArrayList<>();

        ScriptedModel then(AgentReply t) { script.add(t); return this; }

        @Override public AgentReply next(List<AgentMessage> history, List<ToolSpec> tools) {
            seen.add(List.copyOf(history));
            seenTools.add(List.copyOf(tools));
            if (script.isEmpty()) return AgentReply.finalText("（剧本用尽）");
            return script.poll();
        }
    }

    private static Tool echo(String name) {
        return new Tool() {
            @Override public String name() { return name; }
            @Override public String description() { return name; }
            @Override public Map<String, Object> parametersSchema() {
                return Map.of("type", "object",
                    "properties", Map.of("q", Map.of("type", "string")),
                    "required", List.of("q"));
            }
            @Override public ToolResult invoke(Map<String, Object> args) throws Exception {
                return ToolResult.ok(invokeText(args));
            }

            private String invokeText(Map<String, Object> args) { return name + ":" + args.get("q"); }
        };
    }

    // ── 基本循环 ────────────────────────────────────────────

    @Test
    void noToolCall_finishesInOneTurn() {
        var model = new ScriptedModel().then(AgentReply.finalText("直接回答"));
        var outcome = new AgentLoop().run(model, new ToolRegistry(), "你好");

        assertTrue(outcome.normal());
        assertEquals(StopReason.MODEL_DONE, outcome.stop());
        assertEquals(1, outcome.turns());
        assertEquals("直接回答", outcome.finalText());
        assertEquals(0, outcome.toolCalls());
    }

    /** 回答出现止损/前低但没有本轮 get_price_history：强制补一轮工具再收尾。 */
    @Test
    void forcesPriceHistoryForStopReferenceWithoutCurrentToolRun() {
        var reg = new ToolRegistry().register(echo("get_price_history"));
        var model = new ScriptedModel()
            .then(AgentReply.finalText("收盘破 197.66 元止损"))
            .then(AgentReply.calls(AgentReply.call("c1", "get_price_history",
                Map.of("code", "300750"))))
            .then(AgentReply.finalText("已补查 197.66 元"));

        var outcome = new AgentLoop().run(model, reg, "300750 怎么止损？");

        assertTrue(outcome.normal());
        assertEquals(3, outcome.turns());
        assertEquals(1, outcome.toolCalls());
        assertEquals("已补查 197.66 元", outcome.finalText());
        var secondHistory = model.seen.get(1);
        assertTrue(secondHistory.stream().anyMatch(m -> m.role() == AgentMessage.Role.USER
            && m.text().contains("get_price_history")), secondHistory.toString());
        var thirdHistory = model.seen.get(2);
        assertTrue(thirdHistory.stream().anyMatch(m -> m.role() == AgentMessage.Role.TOOL
            && "get_price_history".equals(m.toolName())), thirdHistory.toString());
    }

    /**
     * 强制补工具时必须先作废已流出的正文。
     *
     * <p>不发作废事件，客户端会把"补查前的结论"和"补查后的结论"并排显示 ——
     * 云端实测出现过两段完整回答，用户不知道该信哪段。
     */
    @Test
    void forcedFollowUpRetractsStreamedAnswerFirst() {
        var reg = new ToolRegistry().register(echo("get_price_history"));
        var model = new ScriptedModel()
            .then(AgentReply.finalText("收盘破 197.66 元止损"))
            .then(AgentReply.calls(AgentReply.call("c1", "get_price_history",
                Map.of("code", "300750"))))
            .then(AgentReply.finalText("已补查 197.66 元"));

        var events = new ArrayList<AgentEvent>();
        var outcome = new AgentLoop(5, 5, events::add).run(model, reg, "300750 怎么止损？");

        assertTrue(outcome.normal());
        var retract = -1;
        var toolAfter = -1;
        for (int i = 0; i < events.size(); i++) {
            if (retract < 0 && events.get(i) instanceof AgentEvent.AnswerRetracted) retract = i;
            if (retract >= 0 && events.get(i) instanceof AgentEvent.ToolStarted) {
                toolAfter = i;
                break;
            }
        }
        assertTrue(retract >= 0, "缺证据重写必须先作废旧正文：" + events);
        assertTrue(toolAfter > retract, "作废要发生在补工具之前：" + events);
        assertEquals("missing_evidence", ((AgentEvent.AnswerRetracted) events.get(retract)).reason());
    }

    /** 回答同时含止损、策略阈值、单季财务数字：三类工具一次补齐。 */
    @Test
    void forcesAllMissingEvidenceToolsInOneBatch() {
        var reg = new ToolRegistry()
            .register(echo("get_price_history"))
            .register(echo("get_profile"))
            .register(echo("get_fundamentals"));
        var model = new ScriptedModel()
            .then(AgentReply.finalText("单季毛利率 20.69%，仓位 20%，跌破 197.66 止损"))
            .then(AgentReply.calls(
                AgentReply.call("h1", "get_price_history", Map.of("code", "300750")),
                AgentReply.call("p1", "get_profile", Map.of()),
                AgentReply.call("f1", "get_fundamentals", Map.of("code", "300750"))))
            .then(AgentReply.finalText("已用工具补查"));

        var outcome = new AgentLoop().run(model, reg, "300750 怎么止损？");

        assertTrue(outcome.normal());
        assertEquals(3, outcome.toolCalls());
        assertEquals("已用工具补查", outcome.finalText());
        var secondHistory = model.seen.get(1);
        assertTrue(secondHistory.stream().anyMatch(m -> m.role() == AgentMessage.Role.USER
            && m.text().contains("get_price_history")
            && m.text().contains("get_profile")
            && m.text().contains("get_fundamentals")), secondHistory.toString());
    }

    /** 链式：模型看完工具结果再决定下一个 —— 这就是"控制流在模型里"。 */
    @Test
    void toolResultsAreFedBack_andModelChainsNextStep() {
        var reg = new ToolRegistry().register(echo("a")).register(echo("b"));
        var model = new ScriptedModel()
            .then(AgentReply.calls(AgentReply.call("c1", "a", Map.of("q", "1"))))
            .then(AgentReply.calls(AgentReply.call("c2", "b", Map.of("q", "2"))))
            .then(AgentReply.finalText("综合结果"));

        var outcome = new AgentLoop().run(model, reg, "任务");

        assertTrue(outcome.normal());
        assertEquals(3, outcome.turns());
        assertEquals(2, outcome.toolCalls());
        assertEquals("综合结果", outcome.finalText());

        // 第三次调用模型时，历史里必须已经包含两条工具结果，且 toolCallId 对得上
        var thirdHistory = model.seen.get(2);
        var toolMsgs = thirdHistory.stream()
            .filter(m -> m.role() == AgentMessage.Role.TOOL).toList();
        assertEquals(2, toolMsgs.size());
        assertEquals("c1", toolMsgs.get(0).toolCallId());
        assertEquals("a:1", toolMsgs.get(0).text());
        assertEquals("c2", toolMsgs.get(1).toolCallId());
        assertEquals("b:2", toolMsgs.get(1).text());
    }

    /** 声明必须原样传给模型（顺序稳定，且与执行同源）。 */
    @Test
    void toolSpecsArePassedToModel() {
        var reg = new ToolRegistry().register(echo("x")).register(echo("y"));
        var model = new ScriptedModel().then(AgentReply.finalText("ok"));
        new AgentLoop().run(model, reg, "t");

        assertEquals(List.of("x", "y"),
            model.seenTools.get(0).stream().map(ToolSpec::name).toList());
    }

    // ── 失败处理：回灌而不是上抛 ─────────────────────────────

    @Test
    void unknownTool_errorWithAvailableNamesIsFedBack() {
        var reg = new ToolRegistry().register(echo("search_news"));
        var model = new ScriptedModel()
            .then(AgentReply.calls(AgentReply.call("c1", "searchNwes", Map.of("q", "x"))))
            .then(AgentReply.finalText("改用正确的工具"));

        var outcome = new AgentLoop().run(model, reg, "t");

        assertTrue(outcome.normal(), "未知工具不应终止对话");
        assertEquals(1, outcome.toolFailures());

        var fedBack = model.seen.get(1).stream()
            .filter(m -> m.role() == AgentMessage.Role.TOOL).findFirst().orElseThrow();
        assertTrue(fedBack.text().contains("Unknown ability"), fedBack.text());
        assertTrue(fedBack.text().contains("search_news"), "必须带可用名单: " + fedBack.text());
    }

    @Test
    void missingArg_isFedBackNotThrown() {
        var reg = new ToolRegistry().register(echo("needs_q"));
        var model = new ScriptedModel()
            .then(AgentReply.calls(AgentReply.call("c1", "needs_q", Map.of())))
            .then(AgentReply.finalText("补参数"));

        var outcome = new AgentLoop().run(model, reg, "t");

        assertTrue(outcome.normal());
        assertEquals(1, outcome.toolFailures());
        var fedBack = model.seen.get(1).stream()
            .filter(m -> m.role() == AgentMessage.Role.TOOL).findFirst().orElseThrow();
        assertTrue(fedBack.text().contains("缺少必填参数"), fedBack.text());
    }

    @Test
    void abilityThrowing_isFedBackWithOriginalMessage() {
        var reg = new ToolRegistry().register(new Tool() {
            @Override public String name() { return "boom"; }
            @Override public String description() { return "会炸"; }
            @Override public Map<String, Object> parametersSchema() { return Map.of("type", "object"); }
            @Override public ToolResult invoke(Map<String, Object> args) throws Exception {
                return ToolResult.ok(invokeText(args));
            }

            private String invokeText(Map<String, Object> args) { throw new IllegalStateException("上游 503"); }
        });
        var model = new ScriptedModel()
            .then(AgentReply.calls(AgentReply.call("c1", "boom", Map.of())))
            .then(AgentReply.finalText("换个办法"));

        var outcome = new AgentLoop().run(model, reg, "t");

        assertTrue(outcome.normal());
        assertEquals(1, outcome.toolFailures());
        var fedBack = model.seen.get(1).stream()
            .filter(m -> m.role() == AgentMessage.Role.TOOL).findFirst().orElseThrow();
        assertTrue(fedBack.text().contains("上游 503"), "必须保留原文: " + fedBack.text());
    }

    // ── 结构化工具结果 ──────────────────────────────────────

    /** PARTIAL 是执行了，但不是全部成功：不计失败，toolRuns 带计数。 */
    @Test
    void partialToolResultIsStructured() {
        var reg = new ToolRegistry().register(new Tool() {
            @Override public String name() { return "refresh"; }
            @Override public String description() { return "批量刷新"; }
            @Override public Map<String, Object> parametersSchema() { return Map.of("type", "object"); }

            @Override public ToolResult invoke(Map<String, Object> args) {
                return ToolResult.partial("合计 2 成功 / 1 失败", 2, 1);
            }
        });
        var model = new ScriptedModel()
            .then(AgentReply.calls(AgentReply.call("c1", "refresh", Map.of())))
            .then(AgentReply.finalText("ok"));
        var events = new ArrayList<AgentEvent>();
        var outcome = new AgentLoop(AgentLoop.DEFAULT_MAX_TURNS,
            AgentLoop.DEFAULT_MAX_TOOL_CALLS_PER_TURN, events::add).run(model, reg, "t");

        assertEquals(0, outcome.toolFailures(), "PARTIAL 不是失败");
        assertEquals(1, outcome.toolRuns().size());
        var run = outcome.toolRuns().get(0);
        assertEquals(ToolStatus.PARTIAL, run.status());
        assertEquals(2, run.succeeded());
        assertEquals(1, run.failed());

        var fedBack = model.seen.get(1).stream()
            .filter(m -> m.role() == AgentMessage.Role.TOOL).findFirst().orElseThrow();
        assertEquals("合计 2 成功 / 1 失败", fedBack.text());

        var finished = events.stream().filter(e -> e instanceof AgentEvent.ToolFinished)
            .map(AgentEvent.ToolFinished.class::cast).findFirst().orElseThrow();
        assertEquals(ToolStatus.PARTIAL, finished.status());
        assertEquals(2, finished.succeeded());
        assertEquals(1, finished.failed());
    }

    /** 工具自己返回 FAILED：计入失败，status 也带出去。 */
    @Test
    void semanticFailedResultIsStructured() {
        var reg = new ToolRegistry().register(new Tool() {
            @Override public String name() { return "refresh"; }
            @Override public String description() { return "批量刷新"; }
            @Override public Map<String, Object> parametersSchema() { return Map.of("type", "object"); }

            @Override public ToolResult invoke(Map<String, Object> args) {
                return ToolResult.failed("刷新失败：上游 503");
            }
        });
        var model = new ScriptedModel()
            .then(AgentReply.calls(AgentReply.call("c1", "refresh", Map.of())))
            .then(AgentReply.finalText("ok"));
        var outcome = new AgentLoop().run(model, reg, "t");

        assertEquals(1, outcome.toolFailures());
        var run = outcome.toolRuns().get(0);
        assertEquals(ToolStatus.FAILED, run.status());
        assertEquals(0, run.succeeded());
        assertEquals(1, run.failed());
    }

    /** HITL：ASK 在批次执行前暂停，不执行、不计工具失败，pendingCalls 带原 callId。 */
    @Test
    void approvalPausesBeforeExecuting() {
        var reg = new ToolRegistry().register(echo("save"));
        var model = new ScriptedModel()
            .then(AgentReply.calls(AgentReply.call("c1", "save", Map.of("q", "x"))))
            .then(AgentReply.finalText("等确认"));
        var outcome = new AgentLoop(spec -> ToolGate.Decision.ASK).run(model, reg, "t");

        assertEquals(StopReason.HITL_PENDING, outcome.stop());
        assertEquals(0, outcome.toolFailures(), "暂停不是工具失败");
        assertTrue(outcome.toolRuns().isEmpty(), "待审批工具没有执行");
        assertEquals(1, outcome.pendingCalls().size());
        assertEquals("c1", outcome.pendingCalls().get(0).callId());
    }

    /** 输出被 max_tokens 截断：不执行半截工具调用，也不记成 MODEL_DONE。 */
    @Test
    void maxTokensDoesNotExecuteTruncatedToolCalls() {
        var ran = new ArrayList<String>();
        var reg = new ToolRegistry().register(echo("a"));
        var reply = new AgentReply(
            List.of(AgentReply.call("c1", "a", Map.of("q", "x"))),
            List.of(new AgentContentBlock.Text("半截回答")),
            ModelStopReason.MAX_TOKENS,
            com.jujin.agent.runtime.core.ModelUsage.empty());
        var model = new ScriptedModel().then(reply);
        var events = new ArrayList<AgentEvent>();

        var outcome = new AgentLoop(5, 5, events::add).run(model, reg, "hi");

        assertEquals(StopReason.MAX_TOKENS, outcome.stop());
        assertEquals("半截回答", outcome.finalText());
        assertEquals(0, outcome.toolCalls(), "截断的 tool_calls 不能执行");
        assertEquals(StopReason.MAX_TOKENS,
            events.stream().filter(AgentEvent.Finished.class::isInstance)
                .map(AgentEvent.Finished.class::cast).findFirst().orElseThrow().reason());
    }

    /** 模型明确 refusal：保留可见文本，但循环用 REFUSAL 收尾，不当正常完成。 */
    @Test
    void refusalIsExplicitStopNotModelDone() {
        var reply = new AgentReply(List.of(),
            List.of(new AgentContentBlock.Text("我不能协助这个请求")),
            ModelStopReason.REFUSAL,
            com.jujin.agent.runtime.core.ModelUsage.empty());
        var model = new ScriptedModel().then(reply);
        var events = new ArrayList<AgentEvent>();

        var outcome = new AgentLoop(5, 5, events::add).run(model, new ToolRegistry(), "hi");

        assertEquals(StopReason.REFUSAL, outcome.stop());
        assertEquals("我不能协助这个请求", outcome.finalText());
        assertNull(outcome.error(), "refusal 不是模型故障");
        assertEquals(StopReason.REFUSAL,
            events.stream().filter(AgentEvent.Finished.class::isInstance)
                .map(AgentEvent.Finished.class::cast).findFirst().orElseThrow().reason());
    }

    /** 引用随最终 AgentReply 进入 Outcome，供同步 HTTP/事件流展示。 */
    @Test
    void citationsFromFinalReplyAreKeptInOutcome() {
        var citation = new AgentCitation("https://a.example", "来源", "原文");
        var reply = new AgentReply(List.of(),
            List.of(new AgentContentBlock.Text("答", List.of(citation))),
            ModelStopReason.END_TURN,
            com.jujin.agent.runtime.core.ModelUsage.empty());
        var model = new ScriptedModel().then(reply);

        var outcome = new AgentLoop(5, 5, null).run(model, new ToolRegistry(), "hi");

        assertEquals(1, outcome.citations().size());
        assertEquals("https://a.example", outcome.citations().get(0).url());
    }

    // ── 上限与终止：显式，不静默 ────────────────────────────

    /** 模型无限自循环 → 硬停止，且结果里说清"没做完"。 */
    @Test
    void maxTurns_hardStopsAndSaysSo() {
        var reg = new ToolRegistry().register(echo("loop"));
        var model = new ScriptedModel();
        for (int i = 0; i < 20; i++) {
            model.then(AgentReply.calls(AgentReply.call("c" + i, "loop", Map.of("q", "x"))));
        }

        var outcome = new AgentLoop(3, 8, null).run(model, reg, "t");

        assertEquals(StopReason.MAX_TURNS, outcome.stop());
        assertFalse(outcome.normal());
        assertEquals(3, outcome.turns());
        assertEquals(3, outcome.toolCalls());
        assertNotNull(outcome.error());
        assertTrue(outcome.error().contains("轮数上限"), outcome.error());
    }

    /** 单轮要求过多工具 → 不静默截断，回灌"超限"提示让模型自己收敛。 */
    @Test
    void tooManyToolCallsInOneTurn_isRefusedWithHint() {
        var reg = new ToolRegistry().register(echo("t"));
        var calls = new AgentToolCall[5];
        for (int i = 0; i < 5; i++) calls[i] = AgentReply.call("c" + i, "t", Map.of("q", "x"));
        var model = new ScriptedModel()
            .then(AgentReply.calls(calls))
            .then(AgentReply.finalText("收敛了"));

        var outcome = new AgentLoop(5, 3, null).run(model, reg, "t");

        assertTrue(outcome.normal());
        assertEquals(0, outcome.toolCalls(), "超限那一轮不得真的执行");
        var hint = model.seen.get(1).stream()
            .filter(m -> m.role() == AgentMessage.Role.TOOL).findFirst().orElseThrow();
        assertTrue(hint.text().contains("REFUSED"), hint.text());
        assertTrue(hint.text().contains("3"), "要说明上限: " + hint.text());
    }

    @Test
    void modelError_terminatesExplicitly() {
        var model = new AgentModel() {
            @Override public AgentReply next(List<AgentMessage> h, List<ToolSpec> t) {
                throw new IllegalStateException("连接超时");
            }
        };
        var outcome = new AgentLoop().run(model, new ToolRegistry(), "t");

        assertEquals(StopReason.MODEL_ERROR, outcome.stop());
        assertEquals("连接超时", outcome.error());
        assertEquals(0, outcome.turns());
    }

    // ── 事件流 ──────────────────────────────────────────────

    @Test
    void eventsDescribeEveryStep() {
        var reg = new ToolRegistry().register(echo("a"));
        var model = new ScriptedModel()
            .then(AgentReply.calls(AgentReply.call("c1", "a", Map.of("q", "1"))))
            .then(AgentReply.finalText("完成"));

        var events = new ArrayList<AgentEvent>();
        new AgentLoop(5, 4, events::add).run(model, reg, "t");

        assertTrue(events.stream().anyMatch(e -> e instanceof AgentEvent.TurnStarted));
        assertTrue(events.stream().anyMatch(e -> e instanceof AgentEvent.ModelResponded m
            && m.toolCallCount() == 1));
        assertTrue(events.stream().anyMatch(e -> e instanceof AgentEvent.ToolStarted s
            && "a".equals(s.toolName())));
        assertTrue(events.stream().anyMatch(e -> e instanceof AgentEvent.ToolFinished f
            && f.ok()));
        var last = (AgentEvent.Finished) events.get(events.size() - 1);
        assertEquals(StopReason.MODEL_DONE, last.reason());
        assertEquals(1, last.toolCalls());
    }

    /** 观察者抛异常不得影响主流程。 */
    @Test
    void faultyEventSink_doesNotBreakLoop() {
        var reg = new ToolRegistry().register(echo("a"));
        var model = new ScriptedModel().then(AgentReply.finalText("ok"));
        var outcome = new AgentLoop(3, 3, e -> { throw new RuntimeException("sink 坏了"); })
            .run(model, reg, "t");
        assertTrue(outcome.normal());
    }
}
