package com.jujin.agent.runtime.command;

import com.jujin.agent.runtime.tool.AbilityContext;

import java.util.Map;

/** 命令的真实执行体；账户与事件出口都在 {@link AbilityContext} 里。 */
@FunctionalInterface
public interface CommandHandler {
    CommandResult execute(AbilityContext context, Map<String, Object> args) throws Exception;
}
