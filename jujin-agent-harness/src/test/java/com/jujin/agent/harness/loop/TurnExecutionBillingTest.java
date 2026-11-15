package com.jujin.agent.harness.loop;

import com.jujin.agent.effects.ApprovalPolicy;
import com.jujin.agent.harness.ability.AbilityCatalog;
import com.jujin.agent.runtime.billing.AgentBill;
import com.jujin.agent.runtime.billing.AgentBilling;
import com.jujin.agent.runtime.core.AgentContentBlock;
import com.jujin.agent.runtime.core.AgentMessage;
import com.jujin.agent.runtime.core.AgentModel;
import com.jujin.agent.runtime.core.AgentReply;
import com.jujin.agent.runtime.core.ModelStopReason;
import com.jujin.agent.runtime.core.ModelUsage;
import com.jujin.agent.runtime.core.Sensitivity;
import com.jujin.agent.runtime.core.ToolSpec;
import com.jujin.agent.runtime.tool.Ability;
import com.jujin.agent.runtime.tool.AbilityContext;
import com.jujin.agent.runtime.tool.Tool;
import com.jujin.agent.runtime.tool.ToolResult;
import com.jujin.agent.storage.AccountContext;
import com.jujin.agent.storage.Market;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertSame;

/** 账单是 TurnExecution.Result 的一部分；真实一轮要把 usage 计价进去。 */
class TurnExecutionBillingTest {

    @Test
    void resultCarriesAgentBilling() {
        var bill = new AgentBill(new BigDecimal("0.42"), "CNY", "2026-11-14",
            new ModelUsage(100, 20, 0, 0), List.of());
        var result = new TurnExecution.Result("答", false, "MODEL_DONE", 1, 0, 0,
            List.of(), List.of(), null, bill);

        assertSame(bill, result.billing());
    }

    @Test
    void realTurnQuotesAggregatedUsage() throws Exception {
        var usage = new ModelUsage(1000, 200, 0, 100);
        var billing = AgentBilling.fromJson("""
            {"stub-model":{"currency":"CNY","inputPer1m":"1.00",
                           "outputPer1m":"2.00","cacheHitPer1m":"0.10"}}
            """, "2026-11-15");
        var catalog = new AbilityCatalog(List.of(new Ability() {
            @Override public String id() { return "test"; }
            @Override public String name() { return "test"; }
            @Override public String description() { return "test"; }
            @Override public List<Tool> toolsFor(AbilityContext ctx) {
                return List.of(new Tool() {
                    @Override public String name() { return "echo"; }
                    @Override public String description() { return "echo"; }
                    @Override public Sensitivity sensitivity() { return Sensitivity.READ; }
                    @Override public Map<String, Object> parametersSchema() {
                        return Map.of("type", "object", "properties", Map.of());
                    }
                    @Override public ToolResult invoke(Map<String, Object> args) {
                        return ToolResult.ok("ok");
                    }
                });
            }
        }));

        var result = new TurnExecution(catalog, new UsageModel(usage), ApprovalPolicy.permissive())
            .withBilling(billing, "stub-model")
            .body(AccountContext.local(), Market.CN, "你好")
            .run(ctx());

        var bill = result.billing();
        org.junit.jupiter.api.Assertions.assertNotNull(bill);
        org.junit.jupiter.api.Assertions.assertEquals("CNY", bill.currency());
        org.junit.jupiter.api.Assertions.assertEquals("2026-11-15", bill.priceVersion());
        org.junit.jupiter.api.Assertions.assertEquals(0,
            new BigDecimal("0.00131000").compareTo(bill.amount()));
        org.junit.jupiter.api.Assertions.assertEquals(1000, bill.usage().inputTokens());
    }

    private static TurnRunner.Context ctx() {
        return new TurnRunner.Context() {
            @Override public String accountId() { return "local"; }
            @Override public String sessionId() { return "s1"; }
            @Override public boolean cancelled() { return false; }
            @Override public void log(String message) { }
            @Override public AbilityContext.EventSink events() {
                return AbilityContext.EventSink.NOOP;
            }
            @Override public List<AgentMessage> history() { return List.of(); }
        };
    }

    private static final class UsageModel implements AgentModel {
        private final ModelUsage usage;
        private Consumer<ModelUsage> onUsage;

        UsageModel(ModelUsage usage) { this.usage = usage; }

        @Override public AgentModel withUsage(Consumer<ModelUsage> onUsage) {
            var next = new UsageModel(usage);
            next.onUsage = onUsage;
            return next;
        }

        @Override public AgentModel withSystemPrompt(String prompt) { return this; }

        @Override public AgentReply next(List<AgentMessage> history, List<ToolSpec> tools) {
            if (onUsage != null) onUsage.accept(usage);
            return new AgentReply(List.of(),
                List.of(new AgentContentBlock.Text("答")),
                ModelStopReason.END_TURN, usage);
        }
    }
}
