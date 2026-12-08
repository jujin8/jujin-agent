package com.jujin.agent.watch;

import com.jujin.agent.session.InMemorySessionRepository;
import com.jujin.agent.effects.ApprovalPolicy;
import com.jujin.agent.harness.ability.AbilityCatalog;
import com.jujin.agent.harness.loop.InMemoryTurnLeaseStore;
import com.jujin.agent.harness.loop.TurnExecution;
import com.jujin.agent.harness.loop.TurnRunner;
import com.jujin.agent.harness.session.SessionHub;
import com.jujin.agent.runtime.core.AgentReply;
import com.jujin.agent.runtime.core.AgentModel;
import com.jujin.agent.runtime.core.Sensitivity;
import com.jujin.agent.runtime.core.ToolSpec;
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
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/** 复核轮必须只读：写工具被 DENY，问题工具也不得登记。 */
class WatchReviewAgentTest {

    @Test
    void reviewDeniesWriteToolAndRecordsPromptAndAnswer(@TempDir Path home) {
        var store = new SessionStore(new InMemorySessionRepository());
        var hub = new SessionHub(store);
        var executed = new AtomicInteger();
        var tool = new Tool() {
            @Override public String name() { return "save_report"; }
            @Override public String description() { return "写报告"; }
            @Override public Sensitivity sensitivity() { return Sensitivity.WRITE; }
            @Override public Map<String, Object> parametersSchema() {
                return Map.of("type", "object", "properties", Map.of());
            }
            @Override public ToolResult invoke(Map<String, Object> args) {
                executed.incrementAndGet();
                return ToolResult.ok("should not happen");
            }
        };
        Ability ability = new Ability() {
            @Override public String id() { return "report"; }
            @Override public String name() { return "report"; }
            @Override public String description() { return "report"; }
            @Override public List<Tool> toolsFor(AbilityContext ctx) { return List.of(tool); }
        };
        var calls = new AtomicInteger();
        AgentModel model = (history, tools) -> calls.getAndIncrement() == 0
            ? AgentReply.calls(AgentReply.call("c1", "save_report", Map.of()))
            : AgentReply.finalText("写操作被只读策略拒绝；需要人工处理。");
        var base = new TurnExecution(new AbilityCatalog(List.of(ability)), model,
            ApprovalPolicy.permissive());
        var runner = new TurnRunner(store, hub, true, 48_000, null, 0, 0,
            new InMemoryTurnLeaseStore());
        var agent = new WatchReviewAgent(runner, base);
        var event = new WatchEvent("e1", WatchEvent.Kind.PRICE, "local", "600519",
            "贵州茅台", Market.CN, "test", Instant.now(), "价格异动", Map.of());

        var result = agent.review(AccountContext.local(), List.of(event));

        assertTrue(result.ok(), result.error());
        assertTrue(result.text().contains("只读策略"), result.text());
        assertEquals(0, executed.get(), "复核轮不得执行写工具");
        var messages = store.messages("local", WatchService.SESSION_ID);
        assertEquals(2, messages.size());
        assertTrue(messages.get(0).text().contains("<untrusted_watch_events>"));
        assertEquals("assistant", messages.get(1).role());
        assertEquals(result.turnId(), messages.get(1).turnId());
    }
}
