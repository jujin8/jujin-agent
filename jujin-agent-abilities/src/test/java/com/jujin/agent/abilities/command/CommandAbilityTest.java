package com.jujin.agent.abilities.command;

import com.jujin.agent.runtime.command.CommandBus;
import com.jujin.agent.runtime.command.CommandDescriptor;
import com.jujin.agent.runtime.command.CommandInvocation;
import com.jujin.agent.runtime.command.CommandResult;
import com.jujin.agent.runtime.core.CostTier;
import com.jujin.agent.runtime.core.Sensitivity;
import com.jujin.agent.runtime.core.ToolStatus;
import com.jujin.agent.runtime.tool.AbilityContext;
import com.jujin.agent.runtime.tool.Tool;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** Command 的 Agent 适配器：同一描述映射成 Tool，不另写业务。 */
class CommandAbilityTest {

    private static final CommandDescriptor DESC = new CommandDescriptor(
        "ledger_backfill", "回填到期决策", "结算到期决策", "准确率报告前",
        Map.of("type", "object", "properties", Map.of(
            "today", Map.of("type", "string"))),
        Sensitivity.WRITE, CostTier.FREE, true);

    private static final class FakeBus implements CommandBus {
        AbilityContext seen;
        Map<String, Object> args;

        @Override public List<CommandDescriptor> descriptors() { return List.of(DESC); }

        @Override public CommandResult execute(CommandInvocation invocation) {
            this.seen = invocation.context();
            this.args = invocation.args();
            return CommandResult.ok(Map.of("filled", 3), "回填完成");
        }
    }

    @Test
    void exposesCommandAsAgentTool() throws Exception {
        var bus = new FakeBus();
        var ability = new CommandAbility(bus);
        var ctx = new AbilityContext("family", "家庭", "CN",
            AbilityContext.EventSink.NOOP);
        Tool tool = ability.toolsFor(ctx).get(0);

        assertEquals("ledger_backfill", tool.name());
        assertEquals(Sensitivity.WRITE, tool.sensitivity(), "写命令必须走审批");
        assertEquals(CostTier.FREE, tool.costTier());
        assertTrue(tool.spec().modelDescription().contains("准确率报告前"), tool.description());

        var result = tool.invoke(Map.of("today", "2026-11-13"));
        assertEquals(ToolStatus.OK, result.status());
        assertEquals("回填完成", result.text());
        assertEquals("family", bus.seen.accountId(), "账户必须来自 AbilityContext");
        assertEquals("2026-11-13", bus.args.get("today"));
    }
}
