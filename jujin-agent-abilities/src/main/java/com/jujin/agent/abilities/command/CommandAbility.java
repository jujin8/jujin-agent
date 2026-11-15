package com.jujin.agent.abilities.command;

import com.jujin.agent.runtime.command.CommandBus;
import com.jujin.agent.runtime.command.CommandDescriptor;
import com.jujin.agent.runtime.command.CommandInvocation;
import com.jujin.agent.runtime.command.CommandOrigin;
import com.jujin.agent.runtime.core.CostTier;
import com.jujin.agent.runtime.core.Sensitivity;
import com.jujin.agent.runtime.tool.Ability;
import com.jujin.agent.runtime.tool.AbilityContext;
import com.jujin.agent.runtime.tool.Tool;
import com.jujin.agent.runtime.tool.ToolResult;
import com.jujin.freeway.ioc.annotation.Inject;

import java.util.List;
import java.util.Map;

/**
 * 产品命令的 Agent Tool 适配器。
 *
 * <p>它不实现任何业务，只把 {@link CommandBus} 里的命令声明映射成 Tool：
 * 同一个 {@code ledger_backfill} 既可以从 Web/TUI 调，也可以被 agent 调；
 * Agent 侧仍走既有 {@code Sensitivity} 审批闸，不需要另写一套权限。
 */
public final class CommandAbility implements Ability {

    private final CommandBus commands;

    @Inject
    public CommandAbility(CommandBus commands) {
        this.commands = commands;
    }

    @Override public String id() { return "commands"; }
    @Override public String name() { return "产品命令"; }
    @Override public String description() {
        return "可以对产品执行的动作：回填账本等；与 Web/TUI 按钮共用同一执行入口。";
    }
    @Override public String whenToUse() {
        return "用户要求执行一个明确的产品动作（而不是查询/解释）时";
    }

    @Override
    public List<Tool> toolsFor(AbilityContext ctx) {
        return commands.descriptors().stream()
            .map(d -> tool(d, ctx))
            .toList();
    }

    private Tool tool(CommandDescriptor d, AbilityContext ctx) {
        return new Tool() {
            @Override public String name() { return d.id(); }
            @Override public String description() { return d.description(); }
            @Override public String whenToUse() { return d.whenToUse(); }
            @Override public Map<String, Object> parametersSchema() { return d.parametersSchema(); }
            @Override public Sensitivity sensitivity() { return d.sensitivity(); }
            @Override public CostTier costTier() { return d.costTier(); }

            @Override public ToolResult invoke(Map<String, Object> args) {
                return commands.execute(new CommandInvocation(ctx, d.id(), args,
                    CommandOrigin.AGENT, null)).toToolResult();
            }
        };
    }
}
