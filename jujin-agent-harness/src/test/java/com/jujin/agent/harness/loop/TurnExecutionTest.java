package com.jujin.agent.harness.loop;

import com.jujin.agent.storage.AccountContext;
import com.jujin.agent.storage.Market;
import com.jujin.agent.data.session.SessionStore;
import com.jujin.agent.harness.ability.AbilityCatalog;
import com.jujin.agent.harness.loop.TurnRunner;
import com.jujin.agent.harness.session.SessionHub;
import com.jujin.agent.runtime.tool.Ability;
import com.jujin.agent.runtime.tool.AbilityContext;
import com.jujin.agent.runtime.core.AgentMessage;
import com.jujin.agent.runtime.core.AgentModel;
import com.jujin.agent.runtime.tool.ApprovalPolicy;
import com.jujin.agent.runtime.core.Sensitivity;
import com.jujin.agent.runtime.tool.Tool;
import com.jujin.agent.runtime.core.ToolSpec;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * agent 路径 —— **工具的唯一来源是能力池**。
 *
 * <p>验收点不是"能跑"，而是三件事：工具真的来自能力池 · 空池/无模型要明说 ·
 * 审批被拦时这一轮应为"在等答复"而非"完成"。
 */
class TurnExecutionTest {

    private static Ability ability(String id, Tool... tools) {
        return new Ability() {
            @Override public String id() { return id; }
            @Override public String name() { return id; }
            @Override public String description() { return id; }
            @Override public List<Tool> toolsFor(AbilityContext ctx) { return List.of(tools); }
        };
    }

    private static Tool tool(String name, Sensitivity sens, AtomicInteger calls) {
        return new Tool() {
            @Override public String name() { return name; }
            @Override public String description() { return name; }
            @Override public Sensitivity sensitivity() { return sens; }
            @Override public Map<String, Object> parametersSchema() {
                return Map.of("type", "object", "properties", Map.of());
            }
            @Override public String invoke(Map<String, Object> args) {
                calls.incrementAndGet();
                return name + " 结果";
            }
        };
    }

    private static AgentModel scripted(com.jujin.agent.runtime.core.AgentTurn... turns) {
        var q = new java.util.ArrayDeque<>(List.of(turns));
        return new AgentModel() {
            @Override public com.jujin.agent.runtime.core.AgentTurn next(
                    List<AgentMessage> h, List<ToolSpec> t) {
                return q.isEmpty()
                    ? com.jujin.agent.runtime.core.AgentTurn.finalText("（剧本用尽）")
                    : q.poll();
            }
        };
    }

    private static TurnRunner.Context ctx() {
        return new TurnRunner.Context() {
            @Override public String accountId() { return "local"; }
            @Override public String sessionId() { return "s1"; }
            @Override public boolean cancelled() { return false; }
            @Override public void log(String message) { }
            @Override public com.jujin.agent.runtime.tool.AbilityContext.EventSink events() {
                return com.jujin.agent.runtime.tool.AbilityContext.EventSink.NOOP;
            }
            @Override public java.util.List<com.jujin.agent.runtime.core.AgentMessage> history() {
                return java.util.List.of();
            }
        };
    }

    @Test
    void toolsComeFromCatalog() throws Exception {
        var calls = new AtomicInteger();
        var cat = new AbilityCatalog(List.of(
            ability("market", tool("get_quote", Sensitivity.READ, calls)),
            ability("web", tool("web_fetch", Sensitivity.NETWORK, calls))));

        var model = scripted(
            com.jujin.agent.runtime.core.AgentTurn.calls(
                com.jujin.agent.runtime.core.AgentTurn.call("c1", "get_quote", Map.of())),
            com.jujin.agent.runtime.core.AgentTurn.finalText("查完了"));

        var r = new TurnExecution(cat, model, ApprovalPolicy.permissive())
            .body(AccountContext.local(), Market.CN, "查一下").run(ctx());

        assertEquals("查完了", r.text());
        assertEquals(1, calls.get(), "工具应被真的调用");
        assertEquals("MODEL_DONE", r.stop());
    }

    @Test
    void emptyCatalogSaysSo() throws Exception {
        var r = new TurnExecution(new AbilityCatalog(List.of()), scripted(), ApprovalPolicy.permissive())
            .body(AccountContext.local(), Market.CN, "查").run(ctx());
        assertTrue(r.text().contains("没有可用能力"), r.text());
        assertEquals("NO_TOOLS", r.stop());
    }

    @Test
    void missingModelSaysSo() throws Exception {
        var calls = new AtomicInteger();
        var cat = new AbilityCatalog(List.of(ability("m", tool("t", Sensitivity.READ, calls))));
        var r = new TurnExecution(cat, null, ApprovalPolicy.permissive())
            .body(AccountContext.local(), Market.CN, "查").run(ctx());
        assertTrue(r.text().contains("未配置 LLM"), r.text());
        assertEquals("NO_MODEL", r.stop());
        assertEquals(0, calls.get());
    }

    /** 审批被拦 → 本轮是"在等答复"，且**工具不得执行**。 */
    @Test
    void approvalBlockMarksAwaiting() throws Exception {
        var calls = new AtomicInteger();
        var cat = new AbilityCatalog(List.of(
            ability("report", tool("save_report", Sensitivity.WRITE, calls))));
        var model = scripted(
            com.jujin.agent.runtime.core.AgentTurn.calls(
                com.jujin.agent.runtime.core.AgentTurn.call("c1", "save_report", Map.of())),
            com.jujin.agent.runtime.core.AgentTurn.finalText("要存档吗？"));

        var r = new TurnExecution(cat, model, ApprovalPolicy.confirmWrites())
            .body(AccountContext.local(), Market.CN, "存一下").run(ctx());

        assertTrue(r.awaitingApproval(), "WRITE 被拦 ⇒ 在等用户答复");
        assertTrue(TurnExecution.isAwaiting(r));
        assertEquals(0, calls.get(), "被拦的工具不得执行");
    }

    // ── 无人值守（定时任务派生实例）────────────────────────

    /**
     * {@code withApprovals} 派生的实例按新策略执行：白名单内的写工具放行，
     * 其它写入被拒，且**不挂起**。
     *
     * <p>这正是定时任务原来缺的一环：它复用了交互式对话那个 permissive 单例，
     * 于是无人监督时也能改自选、改画像、甚至再建一条定时任务。
     */
    @Test
    void withApprovalsDeniesWritesExceptAllowlist() throws Exception {
        var reportCalls = new AtomicInteger();
        var scheduleCalls = new AtomicInteger();
        var cat = new AbilityCatalog(List.of(
            ability("report", tool("save_report", Sensitivity.WRITE, reportCalls)),
            ability("automation", tool("schedule_create", Sensitivity.WRITE, scheduleCalls))));

        var permissive = new TurnExecution(cat, scripted(
            com.jujin.agent.runtime.core.AgentTurn.calls(
                com.jujin.agent.runtime.core.AgentTurn.call("c1", "save_report", Map.of())),
            com.jujin.agent.runtime.core.AgentTurn.calls(
                com.jujin.agent.runtime.core.AgentTurn.call("c2", "schedule_create", Map.of())),
            com.jujin.agent.runtime.core.AgentTurn.finalText("完")),
            ApprovalPolicy.permissive());

        var r = permissive
            .withApprovals(ApprovalPolicy.unattended(java.util.Set.of("save_report")))
            .body(AccountContext.local(), Market.CN, "跑一轮定时任务").run(ctx());

        assertEquals(1, reportCalls.get(), "白名单内的写工具要执行（定时任务的产物要落库）");
        assertEquals(0, scheduleCalls.get(), "无人值守时不得自建定时任务");
        assertFalse(r.awaitingApproval(),
            "DENY 不能变成 ASK —— 定时任务没人答复，ASK 会把这一轮永远挂住");
    }

    /** 派生实例不改原实例：交互式对话仍按 permissive 跑。 */
    @Test
    void withApprovalsDoesNotMutateSource() throws Exception {
        var derivedCalls = new AtomicInteger();
        var cat = new AbilityCatalog(List.of(
            ability("automation", tool("schedule_create", Sensitivity.WRITE, derivedCalls))));

        new TurnExecution(cat, scripted(
            com.jujin.agent.runtime.core.AgentTurn.calls(
                com.jujin.agent.runtime.core.AgentTurn.call("c1", "schedule_create", Map.of())),
            com.jujin.agent.runtime.core.AgentTurn.finalText("好")), ApprovalPolicy.permissive())
            .withApprovals(ApprovalPolicy.unattended(java.util.Set.of()))
            .body(AccountContext.local(), Market.CN, "建个定时").run(ctx());

        assertEquals(0, derivedCalls.get(), "派生实例应拒绝写入");
    }

    @Test
    void readToolDoesNotAwait() throws Exception {
        var calls = new AtomicInteger();
        var cat = new AbilityCatalog(List.of(
            ability("market", tool("get_quote", Sensitivity.READ, calls))));
        var model = scripted(
            com.jujin.agent.runtime.core.AgentTurn.calls(
                com.jujin.agent.runtime.core.AgentTurn.call("c1", "get_quote", Map.of())),
            com.jujin.agent.runtime.core.AgentTurn.finalText("答"));

        var r = new TurnExecution(cat, model, ApprovalPolicy.confirmWrites())
            .body(AccountContext.local(), Market.CN, "查").run(ctx());

        assertFalse(r.awaitingApproval());
        assertEquals(1, calls.get());
    }

    @Test
    void runsThroughTurnRunnerAndEndsIdle(@TempDir Path dir) {
        var store = new SessionStore(dir);
        var runner = new TurnRunner(store, new SessionHub(store));
        var calls = new AtomicInteger();
        var cat = new AbilityCatalog(List.of(
            ability("market", tool("get_quote", Sensitivity.READ, calls))));
        var model = scripted(
            com.jujin.agent.runtime.core.AgentTurn.calls(
                com.jujin.agent.runtime.core.AgentTurn.call("c1", "get_quote", Map.of())),
            com.jujin.agent.runtime.core.AgentTurn.finalText("答"));

        var result = runner.run("local", "s1",
            new TurnExecution(cat, model, ApprovalPolicy.permissive())
                .body(AccountContext.local(), Market.CN, "查"),
            TurnExecution::awaitingTools);

        assertTrue(result.ok(), result.error());
        assertEquals(SessionStore.TurnState.IDLE, store.turnState("local", "s1"));
        assertEquals(1, calls.get());
    }

    /** 被拦时 TurnRunner 应把会话置为 AWAITING_USER —— 否则下一轮答复接不上。 */
    @Test
    void approvalBlockLeavesSessionAwaiting(@TempDir Path dir) {
        var store = new SessionStore(dir);
        var runner = new TurnRunner(store, new SessionHub(store));
        var calls = new AtomicInteger();
        var cat = new AbilityCatalog(List.of(
            ability("report", tool("save_report", Sensitivity.WRITE, calls))));
        var model = scripted(
            com.jujin.agent.runtime.core.AgentTurn.calls(
                com.jujin.agent.runtime.core.AgentTurn.call("c1", "save_report", Map.of())),
            com.jujin.agent.runtime.core.AgentTurn.finalText("要存档吗？"));

        runner.run("local", "s1",
            new TurnExecution(cat, model, ApprovalPolicy.confirmWrites())
                .body(AccountContext.local(), Market.CN, "存"),
            TurnExecution::awaitingTools);

        assertEquals(SessionStore.TurnState.AWAITING_USER, store.turnState("local", "s1"),
            "审批等待必须落成会话状态");
    }
}
