package com.jujin.agent.harness.loop;

import com.jujin.agent.effects.ApprovalPolicy;
import com.jujin.agent.harness.ability.AbilityCatalog;
import com.jujin.agent.harness.session.SessionHub;
import com.jujin.agent.harness.tool.ToolEvidenceTool;
import com.jujin.agent.runtime.core.AgentMessage;
import com.jujin.agent.runtime.core.AgentModel;
import com.jujin.agent.runtime.core.AgentReply;
import com.jujin.agent.runtime.core.Sensitivity;
import com.jujin.agent.runtime.core.ToolFreshness;
import com.jujin.agent.runtime.core.ToolSpec;
import com.jujin.agent.runtime.ledger.ToolLedger;
import com.jujin.agent.runtime.tool.Ability;
import com.jujin.agent.runtime.tool.AbilityContext;
import com.jujin.agent.runtime.tool.Tool;
import com.jujin.agent.runtime.tool.ToolResult;
import com.jujin.agent.session.SessionStore;
import com.jujin.agent.storage.AccountContext;
import com.jujin.agent.storage.Market;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class ToolLedgerWiringTest {

    private static Ability ability(Tool tool) {
        return new Ability() {
            @Override public String id() { return "probe"; }
            @Override public String name() { return "probe"; }
            @Override public String description() { return "probe"; }
            @Override public List<Tool> toolsFor(AbilityContext ctx) { return List.of(tool); }
        };
    }

    private static Tool quoteTool() {
        return quoteTool(ToolFreshness.UNKNOWN);
    }

    private static Tool quoteTool(ToolFreshness freshness) {
        return new Tool() {
            @Override public String name() { return "get_quote"; }
            @Override public String description() { return "查询行情"; }
            @Override public Sensitivity sensitivity() { return Sensitivity.READ; }
            @Override public ToolFreshness freshness() { return freshness; }
            @Override public Map<String, Object> parametersSchema() {
                return Map.of("type", "object", "properties", Map.of());
            }
            @Override public ToolResult invoke(Map<String, Object> args) {
                return ToolResult.ok("现价 1500；" + "填充".repeat(200) + "RAW-ONLY-TEXT");
            }
        };
    }

    private static AgentModel oneToolThenAnswer() {
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        return new AgentModel() {
            @Override public AgentReply next(List<AgentMessage> h, List<ToolSpec> t) {
                return calls.getAndIncrement() == 0
                    ? AgentReply.calls(AgentReply.call("call-quote-1", "get_quote", Map.of()))
                    : AgentReply.finalText("答");
            }
        };
    }

    @Test
    void ledgerPersistsAndNextTurnSeesSummaryAndExpansionTool(@TempDir Path dir) throws Exception {
        var store = new SessionStore(dir);
        var runner = new TurnRunner(store, new SessionHub(store));
        var catalog = new AbilityCatalog(List.of(ability(quoteTool())));

        var firstTurn = new TurnExecution(catalog, oneToolThenAnswer(), ApprovalPolicy.permissive());
        var firstResult = runner.run("local", "s1",
            ctx -> firstTurn.body(AccountContext.local(), Market.CN, "查行情", ctx.events()).run(ctx),
            TurnExecution::awaitingTools);
        assertTrue(firstResult.ok(), firstResult.error());

        var ledger = ToolLedger.fromEvents(store.events("local", "s1"));
        assertFalse(ledger.isEmpty(), "工具调用必须落成 tool_ledger 事件");
        assertTrue(ledger.entries().stream().anyMatch(e -> e.text().contains("RAW-ONLY-TEXT")));

        var seenPrompt = new AtomicReference<String>();
        var seenTools = new AtomicReference<List<ToolSpec>>();
        AgentModel capture = new AgentModel() {
            @Override public AgentModel withSystemPrompt(String p) {
                seenPrompt.set(p);
                return this;
            }
            @Override public AgentReply next(List<AgentMessage> h, List<ToolSpec> t) {
                seenTools.set(t);
                return AgentReply.finalText("继续");
            }
        };
        var secondTurn = new TurnExecution(catalog, capture, ApprovalPolicy.permissive());
        var secondResult = runner.run("local", "s1",
            ctx -> secondTurn.body(AccountContext.local(), Market.CN, "刚才查了什么？", ctx.events())
                .run(ctx),
            TurnExecution::awaitingTools);
        assertTrue(secondResult.ok(), secondResult.error());

        assertTrue(seenPrompt.get().contains("evidenceId=call-quote-1"), seenPrompt.get());
        assertTrue(seenPrompt.get().contains("现价 1500"), "摘要应进系统提示");
        assertFalse(seenPrompt.get().contains("RAW-ONLY-TEXT"), "原始正文不能进默认上下文");
        assertTrue(seenTools.get().stream().map(ToolSpec::name).toList()
            .contains(ToolEvidenceTool.NAME), "有台账时必须提供展开工具");
    }
    @Test
    void staleRealtimeEvidenceEmitsRefreshAlert(@TempDir Path dir) throws Exception {
        var store = new SessionStore(dir);
        var runner = new TurnRunner(store, new SessionHub(store));
        var catalog = new AbilityCatalog(List.of(ability(quoteTool(ToolFreshness.REALTIME))));

        var firstTurn = new TurnExecution(catalog, oneToolThenAnswer(), ApprovalPolicy.permissive());
        var first = runner.run("local", "s1",
            ctx -> firstTurn.body(AccountContext.local(), Market.CN, "查行情", ctx.events()).run(ctx),
            TurnExecution::awaitingTools);
        assertTrue(first.ok(), first.error());

        var secondTurn = new TurnExecution(catalog,
            new AgentModel() {
                @Override public AgentReply next(List<AgentMessage> h, List<ToolSpec> t) {
                    return AgentReply.finalText("收到");
                }
            }, ApprovalPolicy.permissive());
        var second = runner.run("local", "s1",
            ctx -> secondTurn.body(AccountContext.local(), Market.CN, "继续", ctx.events()).run(ctx),
            TurnExecution::awaitingTools);
        assertTrue(second.ok(), second.error());

        assertTrue(store.events("local", "s1").stream().anyMatch(e ->
            e.type().equals(com.jujin.agent.runtime.event.SessionEventType
                .TOOL_FRESHNESS_ALERT.type())
                && String.valueOf(e.data().get("action")).equals("refresh_required")),
            "过期实时证据必须产生监控告警事件");
    }

}
