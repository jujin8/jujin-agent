package com.jujin.agent.runtime.command;

import com.jujin.agent.runtime.core.CostTier;
import com.jujin.agent.runtime.core.Sensitivity;

import java.util.Map;

/**
 * 一个**产品命令**的声明 —— Web/TUI 按钮与 Agent Tool 的共享契约。
 *
 * <p>为什么不是直接复用 {@code ToolSpec}：Tool 是**模型侧**的声明（描述、whenToUse、
 * schema 都为了模型选工具）；按钮还需要稳定的产品名称、幂等语义和 UI 可读的
 * 副作用/成本信息。两者共享执行体，但不共享展示契约。
 *
 * <p>副作用默认 {@link Sensitivity#WRITE}（fail-closed）：忘声明的命令应该多问一句，
 * 而不是悄悄执行。只读命令必须显式声明。
 */
public record CommandDescriptor(
    String id,
    String label,
    String description,
    String whenToUse,
    Map<String, Object> parametersSchema,
    Sensitivity sensitivity,
    CostTier costTier,
    boolean idempotent
) {

    public CommandDescriptor {
        if (id == null || id.isBlank()) {
            throw new IllegalArgumentException("command id 不得为空");
        }
        if (label == null || label.isBlank()) label = id;
        if (description == null) description = "";
        if (whenToUse == null) whenToUse = "";
        if (parametersSchema == null) parametersSchema = Map.of("type", "object");
        if (sensitivity == null) sensitivity = Sensitivity.WRITE;
        if (costTier == null) costTier = CostTier.FREE;
    }

    /** 是否执行前需要用户确认。 */
    public boolean mayNeedApproval() {
        return sensitivity.mayNeedApproval();
    }
}
