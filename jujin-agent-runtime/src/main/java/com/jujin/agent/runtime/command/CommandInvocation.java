package com.jujin.agent.runtime.command;

import com.jujin.agent.runtime.tool.AbilityContext;

import java.util.Map;

/**
 * 一次命令调用 —— 除参数外还带**来源**与可选幂等键。
 *
 * <p>来源用于审计（Web/TUI/Agent 不能都写成 web）；幂等键只在命令声明
 * {@code idempotent=true} 时生效，同一个账户+命令+键只执行一次。
 */
public record CommandInvocation(AbilityContext context, String commandId,
                                Map<String, Object> args, CommandOrigin origin,
                                String idempotencyKey) {

    public CommandInvocation {
        if (context == null) throw new IllegalArgumentException("context 不得为 null");
        if (commandId == null || commandId.isBlank()) {
            throw new IllegalArgumentException("commandId 不得为空");
        }
        if (args == null) args = Map.of();
        if (origin == null) origin = CommandOrigin.WEB;
        if (idempotencyKey != null) {
            idempotencyKey = idempotencyKey.strip();
            if (idempotencyKey.isEmpty()) idempotencyKey = null;
            if (idempotencyKey != null && idempotencyKey.length() > 128) {
                throw new IllegalArgumentException("idempotencyKey 不得超过 128 字符");
            }
        }
    }
}
