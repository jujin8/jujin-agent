package com.jujin.agent.harness.loop;

import com.jujin.agent.storage.AccountContext;
import com.jujin.agent.harness.ability.AbilityCatalog;
import com.jujin.agent.harness.loop.TurnRunner;
import com.jujin.agent.runtime.tool.Ability;
import com.jujin.agent.runtime.tool.AbilityContext;
import com.jujin.agent.runtime.core.AgentMessage;
import com.jujin.agent.runtime.core.AgentModel;
import com.jujin.agent.runtime.tool.Tool;
import com.jujin.agent.runtime.tool.ToolResult;
import com.jujin.agent.runtime.core.ToolSpec;
import org.junit.jupiter.api.Test;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 停止信号**确实接到了循环上**（这一层只管接线，循环语义在 {@code AgentLoopCancelTest}）。
 *
 * <p>为什么值得单独钉：{@code TurnRunner.cancel} 只是翻一个布尔值，
 * 而翻完之后有没有人看，是两件事。接线断了的现象是"按了停止，AI 继续把活干完" ——
 * 而这个现象在测试里不会自己冒出来。
 */
class TurnExecutionCancelTest {

    private static final String SID = "s-cancel";

    /** 能力：只挂一个工具，工具执行时会翻转"用户按了停止"。 */
    private static Ability ability(AtomicBoolean cancelled, Runnable onTool) {
        return new Ability() {
            @Override public String id() { return "test"; }
            @Override public String name() { return "测试能力"; }
            @Override public String description() { return "测试"; }

            @Override public List<Tool> toolsFor(AbilityContext ctx) {
                return List.of(new Tool() {
                    @Override public String name() { return "slow_tool"; }
                    @Override public String description() { return "慢工具"; }
                    @Override public Map<String, Object> parametersSchema() {
                        return Map.of("type", "object", "properties", Map.of());
                    }
                    @Override public ToolResult invoke(Map<String, Object> args) throws Exception {
                        return ToolResult.ok(invokeText(args));
                    }

                    private String invokeText(Map<String, Object> args) {
                        onTool.run();
                        return "工具结果";
                    }
                });
            }
        };
    }

    /** 第一轮要工具，第二轮本该给结论。 */
    private static AgentModel model() {
        return new AgentModel() {
            private final Deque<com.jujin.agent.runtime.core.AgentReply> script =
                new ArrayDeque<>(List.of(
                    com.jujin.agent.runtime.core.AgentReply.calls(
                        com.jujin.agent.runtime.core.AgentReply.call("c1", "slow_tool", Map.of())),
                    com.jujin.agent.runtime.core.AgentReply.finalText("不该跑到的结论")));

            @Override public com.jujin.agent.runtime.core.AgentReply next(
                    List<AgentMessage> history, List<ToolSpec> tools) {
                return script.isEmpty()
                    ? com.jujin.agent.runtime.core.AgentReply.finalText("（剧本用尽）")
                    : script.poll();
            }
        };
    }

    /** 最小 Context：只实现这条链路用到的两个方法。 */
    private static TurnRunner.Context ctx(AtomicBoolean cancelled) {
        return new TurnRunner.Context() {
            @Override public String accountId() { return AccountContext.LOCAL_ID; }
            @Override public String sessionId() { return SID; }
            @Override public boolean cancelled() { return cancelled.get(); }
            @Override public void log(String message) { }
            @Override public AbilityContext.EventSink events() { return AbilityContext.EventSink.NOOP; }
            @Override public List<AgentMessage> history() { return List.of(); }
        };
    }

    @Test
    void stopSignalReachesTheLoop() throws Exception {
        var cancelled = new AtomicBoolean(false);
        var catalog = new AbilityCatalog(List.of(ability(cancelled, () -> cancelled.set(true))));
        var turn = new TurnExecution(catalog, model());

        var result = turn.body(AccountContext.local(), null, "跑个工具")
            .run(ctx(cancelled));

        assertEquals("ABORTED", result.stop(), "工具里按了停止 → 下一轮不该再问模型");
        assertFalse(result.awaitingApproval());
    }

    /** 没按停止时行为不变（别把探针接成了"永远停"）。 */
    @Test
    void withoutStopTheTurnCompletes() throws Exception {
        var cancelled = new AtomicBoolean(false);
        var catalog = new AbilityCatalog(List.of(ability(cancelled, () -> { })));
        var turn = new TurnExecution(catalog, model());

        var result = turn.body(AccountContext.local(), null, "跑个工具").run(ctx(cancelled));

        assertEquals("MODEL_DONE", result.stop());
    }

    /** ABORTED 不算失败 —— 上层据此收成 IDLE 而不是 FAILED。 */
    @Test
    void abortedIsNotAFailure() {
        var result = new TurnExecution.Result(null, false, "ABORTED", 1, 1, 0,
            List.of(), List.of(), null, null);
        assertNull(TurnExecution.failureReason(result), "用户主动停止不能记成故障");
    }

    /** 上下文溢出算失败（静默回一个"成功但残缺"的回答最危险）。 */
    @Test
    void contextOverflowIsAFailure() {
        var r = new TurnExecution.Result(null, false, "CONTEXT_OVERFLOW", 5, 3, 0,
            List.of(), List.of(), null, null);
        var why = TurnExecution.failureReason(r);
        assertNotNull(why, "必须报失败，不能当成正常收尾");
        assertTrue(why.contains("上下文"));
    }

    @Test
    void modelDoneAndMaxTurnsSemanticsUnchanged() {
        assertNull(TurnExecution.failureReason(
            new TurnExecution.Result("有结论", false, "MODEL_DONE", 1, 0, 0,
                List.of(), List.of(), null, null)));
        assertNotNull(TurnExecution.failureReason(
            new TurnExecution.Result(null, false, "MAX_TURNS", 8, 9, 0,
                List.of(), List.of(), null, null)),
            "没产出文本却触顶仍是失败");
    }
}
