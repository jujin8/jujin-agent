package com.jujin.agent.harness.loop;

import com.jujin.agent.session.InMemorySessionRepository;
import com.jujin.agent.storage.AccountContext;
import com.jujin.agent.runtime.session.SessionKey;
import com.jujin.agent.session.SessionStore;
import com.jujin.agent.harness.ability.AbilityCatalog;
import com.jujin.agent.harness.loop.TurnExecution;
import com.jujin.agent.effects.ApprovalGrants;
import com.jujin.agent.harness.session.SessionHub;
import com.jujin.agent.effects.ApprovalPolicy;
import com.jujin.agent.runtime.core.Sensitivity;
import com.jujin.agent.runtime.core.ToolSpec;
import com.jujin.agent.runtime.core.AgentModel;
import com.jujin.agent.runtime.core.AgentReply;
import com.jujin.agent.runtime.core.Sensitivity;
import com.jujin.agent.runtime.tool.Ability;
import com.jujin.agent.runtime.tool.AbilityContext;
import com.jujin.agent.runtime.tool.Tool;
import com.jujin.agent.runtime.tool.ToolResult;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 一轮对话的装配点 —— 同步与异步**只应有一个答案**。
 *
 * <p>修复的缺陷：同步/异步聊天各拼一套（策略选择、user/assistant 消息时机、失败判定），
 * 改一处漏一处。这里钉住三件事：策略按客户端能力收紧、用户消息先写、失败会传播。
 */
class TurnFactoryTest {

    private static final String ACC = AccountContext.LOCAL_ID;
    private static final String SID = "s1";

    private static TurnFactory factory(SessionStore store, ApprovalGrants grants) {
        var turns = new TurnRunner(store, new SessionHub(store));
        var async = new AsyncTurns(turns);
        // 空能力池：正好用来验证"部署问题也要按失败传播"
        var agentTurn = new TurnExecution(new AbilityCatalog(List.of()), null);
        return new TurnFactory(turns, async, agentTurn, grants, store);
    }

    private static ToolSpec writeTool(String name) {
        return new ToolSpec(name, "写操作", null, Sensitivity.WRITE, null);
    }

    private static ToolSpec networkTool(String name) {
        return new ToolSpec(name, "联网取数", null, Sensitivity.NETWORK, null);
    }

    /** 客户端没有审批界面（hitl=false）→ 写操作保持放行（本地单用户默认）。 */
    @Test
    void withoutHitlWritesAreAllowed(@TempDir Path dir) {
        var store = new SessionStore(new InMemorySessionRepository());
        var factory = factory(store, new ApprovalGrants());
        assertEquals(com.jujin.agent.runtime.tool.ToolGate.Decision.ALLOW,
            factory.policyFor(ACC, SID, false).decide(writeTool("save_report")));
    }

    /** 客户端声明能处理审批（hitl=true）→ 写操作必须问；已授权的会话直接放行。 */
    @Test
    void withHitlWritesAskUntilGranted(@TempDir Path dir) {
        var store = new SessionStore(new InMemorySessionRepository());
        var grants = new ApprovalGrants();
        var factory = factory(store, grants);

        assertEquals(com.jujin.agent.runtime.tool.ToolGate.Decision.ASK,
            factory.policyFor(ACC, SID, true).decide(writeTool("save_report")));

        grants.grant(SessionKey.of(ACC, SID), "save_report");
        assertEquals(com.jujin.agent.runtime.tool.ToolGate.Decision.ALLOW,
            factory.policyFor(ACC, SID, true).decide(writeTool("save_report")),
            "会话内已授权的工具不该再问");
        assertEquals(com.jujin.agent.runtime.tool.ToolGate.Decision.ASK,
            factory.policyFor(ACC, SID, true).decide(writeTool("add_to_watchlist")),
            "授权是按工具粒度的，不影响其它写工具");
    }

    /**
     * 只读联网取数默认放行；其它联网工具仍要确认。
     *
     * <p>本地数据不全时，agent 应能自己 web_search/web_fetch 补最新公开信息，
     * 不能每一步都等用户点允许。
     */
    @Test
    void withHitlAllowsReadOnlyWebToolsByDefault(@TempDir Path dir) {
        var store = new SessionStore(new InMemorySessionRepository());
        var factory = factory(store, new ApprovalGrants());

        for (String name : List.of("web_search", "web_fetch", "search_news")) {
            assertEquals(com.jujin.agent.runtime.tool.ToolGate.Decision.ALLOW,
                factory.policyFor(ACC, SID, true).decide(networkTool(name)),
                name + " 是只读联网取数，默认放行");
        }
        assertEquals(com.jujin.agent.runtime.tool.ToolGate.Decision.ASK,
            factory.policyFor(ACC, SID, true).decide(networkTool("get_fund_flow")),
            "其它 NETWORK 工具仍按 confirmWrites 询问");
    }

    /** 成功消息带 stop/kind/usable，历史 API 能据此判断是否可作为上下文。 */
    @Test
    void successfulAssistantMessageCarriesStatusMetadata(@TempDir Path dir) {
        var store = new SessionStore(new InMemorySessionRepository());
        var turns = new TurnRunner(store, new SessionHub(store));
        var async = new AsyncTurns(turns);
        var ability = new Ability() {
            @Override public String id() { return "demo"; }
            @Override public String name() { return "demo"; }
            @Override public String description() { return "demo"; }
            @Override public List<Tool> toolsFor(AbilityContext ctx) {
                return List.of(new Tool() {
                    @Override public String name() { return "ping"; }
                    @Override public String description() { return "ping"; }
                    @Override public Sensitivity sensitivity() { return Sensitivity.READ; }
                    @Override public java.util.Map<String, Object> parametersSchema() {
                        return java.util.Map.of("type", "object", "properties", java.util.Map.of());
                    }
                    @Override public ToolResult invoke(java.util.Map<String, Object> args) {
                        return ToolResult.ok("pong");
                    }
                });
            }
        };
        AgentModel model = (history, tools) -> AgentReply.finalText("答");
        var turn = new TurnExecution(new AbilityCatalog(List.of(ability)), model,
            ApprovalPolicy.permissive());
        var factory = new TurnFactory(turns, async, turn, new ApprovalGrants(), store);

        var outcome = factory.runInteractive(AccountContext.local(), "meta", "你好", false);

        assertTrue(outcome.ok(), outcome.error());
        assertTrue(outcome.turnId() != null && !outcome.turnId().isBlank(),
            "同步轮次必须返回 turnId");
        var messages = store.messages(ACC, "meta");
        assertEquals(2, messages.size());
        assertEquals(outcome.turnId(), messages.get(0).turnId(), "user 消息应归属本轮");
        var assistant = messages.stream()
            .filter(m -> "assistant".equals(m.role())).findFirst().orElseThrow();
        assertEquals(outcome.turnId(), assistant.turnId(), "assistant 消息应归属本轮");
        assertEquals("MODEL_DONE", assistant.stop());
        assertEquals("ANSWER", assistant.kind());
        assertTrue(assistant.usable());
    }

    /**
     * 同步一轮：用户消息**先落盘**；部署问题（能力池为空）必须作为失败传播，
     * 且不写空的 assistant 消息。
     */
    @Test
    void runInteractiveRecordsUserThenFailsLoudly(@TempDir Path dir) {
        var store = new SessionStore(new InMemorySessionRepository());
        var outcome = factory(store, new ApprovalGrants())
            .runInteractive(AccountContext.local(), SID, "你好", false);

        assertFalse(outcome.ok(), "能力池为空是部署问题，必须失败");
        assertNotNull(outcome.error());
        var events = store.events(ACC, SID);
        assertTrue(events.stream().anyMatch(e -> "message".equals(e.type())
                && "user".equals(e.data().get("role"))),
            "用户消息要先于这一轮落盘");
        assertFalse(events.stream().anyMatch(e -> "message".equals(e.type())
                && "assistant".equals(e.data().get("role"))),
            "失败时不得写空的 assistant 消息");
    }
    /**
     * 会话忙时同步入口被拒绝：**不能先写 user 消息再发现抢不到闸**。
     *
     * <p>否则 409 之后历史里多出一条“用户说过但根本没跑”的话；用户重发还会出现两遍。
     */
    @Test
    void busySyncDoesNotPersistRejectedInput(@TempDir Path dir) throws Exception {
        var store = new SessionStore(new InMemorySessionRepository());
        var turns = new TurnRunner(store, new SessionHub(store));
        var async = new AsyncTurns(turns);
        var factory = new TurnFactory(turns, async,
            new TurnExecution(new AbilityCatalog(List.of()), null),
            new ApprovalGrants(), store);

        var started = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var holder = Thread.ofVirtual().start(() -> {
            try {
                turns.run(ACC, SID, ctx -> {
                    started.countDown();
                    release.await(5, TimeUnit.SECONDS);
                    return "占住";
                }, null);
            } catch (Exception ignored) {
                // 测试只关心闸
            }
        });
        assertTrue(started.await(2, TimeUnit.SECONDS), "第一轮应已占住会话闸");

        var rejected = factory.runInteractive(AccountContext.local(), SID, "被拒绝的话", false);
        release.countDown();
        holder.join(5_000);

        assertFalse(rejected.ok());
        assertTrue(store.events(ACC, SID).stream()
                .noneMatch(e -> "message".equals(e.type())
                    && "user".equals(e.data().get("role"))
                    && "被拒绝的话".equals(e.data().get("text"))),
            "没抢到闸的输入不能留在历史上");
    }


}
