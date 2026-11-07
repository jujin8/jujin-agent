package com.jujin.agent.harness.agent;

import com.jujin.agent.data.AccountContext;
import com.jujin.agent.data.Market;
import com.jujin.agent.data.session.SessionStore;
import com.jujin.agent.harness.ability.AbilityCatalog;
import com.jujin.agent.harness.loop.TurnRunner;
import com.jujin.agent.harness.session.SessionHub;
import com.jujin.agent.runtime.Ability;
import com.jujin.agent.runtime.AbilityContext;
import com.jujin.agent.runtime.AgentMessage;
import com.jujin.agent.runtime.AgentModel;
import com.jujin.agent.runtime.ApprovalPolicy;
import com.jujin.agent.runtime.Sensitivity;
import com.jujin.agent.runtime.Tool;
import com.jujin.agent.runtime.ToolSpec;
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
class AgentTurnTest {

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

    private static AgentModel scripted(com.jujin.agent.runtime.AgentTurn... turns) {
        var q = new java.util.ArrayDeque<>(List.of(turns));
        return new AgentModel() {
            @Override public com.jujin.agent.runtime.AgentTurn next(
                    List<AgentMessage> h, List<ToolSpec> t) {
                return q.isEmpty()
                    ? com.jujin.agent.runtime.AgentTurn.finalText("（剧本用尽）")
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
            @Override public com.jujin.agent.runtime.AbilityContext.EventSink events() {
                return com.jujin.agent.runtime.AbilityContext.EventSink.NOOP;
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
            com.jujin.agent.runtime.AgentTurn.calls(
                com.jujin.agent.runtime.AgentTurn.call("c1", "get_quote", Map.of())),
            com.jujin.agent.runtime.AgentTurn.finalText("查完了"));

        var r = new AgentTurn(cat, model, ApprovalPolicy.permissive())
            .body(AccountContext.local(), Market.CN, "查一下").run(ctx());

        assertEquals("查完了", r.text());
        assertEquals(1, calls.get(), "工具应被真的调用");
        assertEquals("MODEL_DONE", r.stop());
    }

    @Test
    void emptyCatalogSaysSo() throws Exception {
        var r = new AgentTurn(new AbilityCatalog(List.of()), scripted(), ApprovalPolicy.permissive())
            .body(AccountContext.local(), Market.CN, "查").run(ctx());
        assertTrue(r.text().contains("没有可用能力"), r.text());
        assertEquals("NO_TOOLS", r.stop());
    }

    @Test
    void missingModelSaysSo() throws Exception {
        var calls = new AtomicInteger();
        var cat = new AbilityCatalog(List.of(ability("m", tool("t", Sensitivity.READ, calls))));
        var r = new AgentTurn(cat, null, ApprovalPolicy.permissive())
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
            com.jujin.agent.runtime.AgentTurn.calls(
                com.jujin.agent.runtime.AgentTurn.call("c1", "save_report", Map.of())),
            com.jujin.agent.runtime.AgentTurn.finalText("要存档吗？"));

        var r = new AgentTurn(cat, model, ApprovalPolicy.confirmWrites())
            .body(AccountContext.local(), Market.CN, "存一下").run(ctx());

        assertTrue(r.awaitingApproval(), "WRITE 被拦 ⇒ 在等用户答复");
        assertTrue(AgentTurn.isAwaiting(r));
        assertEquals(0, calls.get(), "被拦的工具不得执行");
    }

    @Test
    void readToolDoesNotAwait() throws Exception {
        var calls = new AtomicInteger();
        var cat = new AbilityCatalog(List.of(
            ability("market", tool("get_quote", Sensitivity.READ, calls))));
        var model = scripted(
            com.jujin.agent.runtime.AgentTurn.calls(
                com.jujin.agent.runtime.AgentTurn.call("c1", "get_quote", Map.of())),
            com.jujin.agent.runtime.AgentTurn.finalText("答"));

        var r = new AgentTurn(cat, model, ApprovalPolicy.confirmWrites())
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
            com.jujin.agent.runtime.AgentTurn.calls(
                com.jujin.agent.runtime.AgentTurn.call("c1", "get_quote", Map.of())),
            com.jujin.agent.runtime.AgentTurn.finalText("答"));

        var result = runner.run("local", "s1",
            new AgentTurn(cat, model, ApprovalPolicy.permissive())
                .body(AccountContext.local(), Market.CN, "查"),
            AgentTurn::isAwaiting);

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
            com.jujin.agent.runtime.AgentTurn.calls(
                com.jujin.agent.runtime.AgentTurn.call("c1", "save_report", Map.of())),
            com.jujin.agent.runtime.AgentTurn.finalText("要存档吗？"));

        runner.run("local", "s1",
            new AgentTurn(cat, model, ApprovalPolicy.confirmWrites())
                .body(AccountContext.local(), Market.CN, "存"),
            AgentTurn::isAwaiting);

        assertEquals(SessionStore.TurnState.AWAITING_USER, store.turnState("local", "s1"),
            "审批等待必须落成会话状态");
    }
}
