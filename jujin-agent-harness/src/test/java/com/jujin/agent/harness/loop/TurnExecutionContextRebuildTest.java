package com.jujin.agent.harness.loop;

import com.jujin.agent.harness.ability.AbilityCatalog;
import com.jujin.agent.runtime.context.ContextRebuild;
import com.jujin.agent.runtime.core.AgentContentBlock;
import com.jujin.agent.runtime.core.AgentMessage;
import com.jujin.agent.runtime.core.AgentModel;
import com.jujin.agent.runtime.core.AgentReply;
import com.jujin.agent.runtime.core.ModelStopReason;
import com.jujin.agent.runtime.core.ModelUsage;
import com.jujin.agent.runtime.ledger.ToolLedger;
import com.jujin.agent.runtime.tool.Ability;
import com.jujin.agent.runtime.tool.AbilityContext;
import com.jujin.agent.runtime.tool.Tool;
import com.jujin.agent.runtime.tool.ToolResult;
import com.jujin.agent.storage.AccountContext;
import com.jujin.agent.storage.Market;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** TurnExecution 必须把溢出/重建结果写进事件流，而不是只留在返回值里。 */
class TurnExecutionContextRebuildTest {

    private static Ability bigAbility() {
        var tool = new Tool() {
            @Override public String name() { return "big"; }
            @Override public String description() { return "大结果"; }
            @Override public com.jujin.agent.runtime.core.Sensitivity sensitivity() {
                return com.jujin.agent.runtime.core.Sensitivity.READ;
            }
            @Override public List<String> requiredParams() { return List.of(); }
            @Override public Map<String, Object> parametersSchema() {
                return Map.of("type", "object", "properties", Map.of());
            }
            @Override public ToolResult invoke(Map<String, Object> args) {
                return ToolResult.ok("R".repeat(2_000));
            }
        };
        return new Ability() {
            @Override public String id() { return "big"; }
            @Override public String name() { return "big"; }
            @Override public String description() { return "big"; }
            @Override public List<Tool> toolsFor(AbilityContext ctx) { return List.of(tool); }
        };
    }

    private static TurnExecution turn(AgentModel model, int maxChars) {
        return TurnExecution.builder(new AbilityCatalog(List.of(bigAbility())), model)
            .approvals(com.jujin.agent.effects.ApprovalPolicy.permissive())
            .streaming(false)
            .contextChars(maxChars, 0)
            .toolTimeoutMs(0)
            .build();
    }

    private static AgentModel alwaysToolWithBigText() {
        return (history, tools) -> new AgentReply(
            List.of(AgentReply.call("c1", "big", Map.of())),
            List.of(new AgentContentBlock.Text("Z".repeat(2_000))),
            ModelStopReason.TOOL_USE, ModelUsage.empty());
    }

    @Test
    void overflowWritesRequiredWithCharacterCounts() throws Exception {
        var events = new ArrayList<Map<String, Object>>();
        var ctx = new Ctx(events);

        var result = turn(alwaysToolWithBigText(), 1_000)
            .body(AccountContext.local(), Market.CN, "查", ctx.events()).run(ctx);

        assertEquals("CONTEXT_OVERFLOW", result.stop(), events.toString());
        var required = events.stream()
            .filter(e -> "context_rebuild".equals(e.get("type")))
            .filter(e -> "required".equals(e.get("state")))
            .findFirst().orElseThrow(() -> new AssertionError("必须有 required 事件: " + events));
        assertTrue(((Number) required.get("afterChars")).intValue() > 0);
        assertTrue(((Number) required.get("beforeChars")).intValue() > 0);
    }

    @Test
    void successfulRebuildWritesCompleted() throws Exception {
        var status = ContextRebuild.Status.required(9_000, 9_000).starting(1_000);
        var events = new ArrayList<Map<String, Object>>();
        var ctx = new Ctx(events, status, true);
        AgentModel model = (history, tools) -> AgentReply.finalText("答");

        var result = turn(model, 24_000)
            .body(AccountContext.local(), Market.CN, "继续", ctx.events()).run(ctx);

        assertEquals("MODEL_DONE", result.stop(), events.toString());
        assertTrue(events.stream().anyMatch(e ->
            "context_rebuild".equals(e.get("type")) && "completed".equals(e.get("state"))),
            events.toString());
    }

    private record Ctx(List<Map<String, Object>> captured,
                       ContextRebuild.Status status, boolean rebuilding)
        implements TurnRunner.Context {

        Ctx(List<Map<String, Object>> captured) {
            this(captured, ContextRebuild.Status.healthy(), false);
        }

        @Override public String accountId() { return AccountContext.LOCAL_ID; }
        @Override public String sessionId() { return "s"; }
        @Override public boolean cancelled() { return false; }
        @Override public void log(String message) { }
        @Override public List<AgentMessage> history() { return List.of(); }
        @Override public ToolLedger toolLedger() { return ToolLedger.empty(); }
        @Override public ContextRebuild.Status rebuildStatus() { return status; }
        @Override public boolean rebuilding() { return rebuilding; }
        @Override public AbilityContext.EventSink events() {
            return (type, data) -> {
                var m = new java.util.LinkedHashMap<String, Object>(data == null ? Map.of() : data);
                m.put("type", type);
                captured.add(Map.copyOf(m));
            };
        }
    }
}
