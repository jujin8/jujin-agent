package com.jujin.agent.runtime.command;

import com.jujin.agent.runtime.tool.AbilityContext;

import java.util.List;
import java.util.Map;

/**
 * 产品命令总线 —— Web/TUI/Agent 的唯一执行入口。
 *
 * <p>它只定义**能力边界**，不规定命令如何存储、审批如何实现；
 * 适配器（HTTP、Tool、按钮）都通过同一份 {@link CommandDescriptor} 理解副作用与参数。
 */
public interface CommandBus {

    /** 当前可用命令（顺序稳定，便于 UI 与提示词复现）。 */
    List<CommandDescriptor> descriptors();

    /** 执行一次带来源/幂等键的命令。 */
    CommandResult execute(CommandInvocation invocation);

    /** 兼容调用：默认按 Agent 来源执行，不带幂等键。 */
    default CommandResult execute(AbilityContext context, String commandId,
                                  Map<String, Object> args) {
        return execute(new CommandInvocation(context, commandId, args,
            CommandOrigin.AGENT, null));
    }
}
