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

    /**
     * 执行命令。
     *
     * @param context 账户/事件上下文（绝不由客户端传 accountId）
     * @param commandId 命令 id
     * @param args 命令参数（不含 confirm 等传输层控制字段）
     */
    CommandResult execute(AbilityContext context, String commandId, Map<String, Object> args);
}
