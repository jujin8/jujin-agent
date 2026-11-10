package com.jujin.agent.runtime.core;

import java.util.Map;

/**
 * 工具声明快照 —— 纯数据，不含执行体。
 *
 * <p>独立成一个 record 是为了让上层（如 {@code LlmClient.Tool}）能适配而不必依赖
 * {@link Tool} 的实现细节；两者由 {@link Tool#spec()} 从**同一份定义**产出。
 *
 * @param name             工具名（模型侧标识）
 * @param description      "我干什么"（给模型选工具用）
 * @param whenToUse        "什么场景该想起我"（给编排与分层用；可空）
 * @param sensitivity      副作用等级（审批依据）
 * @param parametersSchema JSON Schema 形式的参数声明
 */
public record ToolSpec(String name, String description, String whenToUse,
                       Sensitivity sensitivity, Map<String, Object> parametersSchema) {

    public ToolSpec {
        if (name == null || name.isBlank()) throw new IllegalArgumentException("tool name 不得为空");
        if (description == null) description = "";
        if (parametersSchema == null) parametersSchema = Map.of("type", "object");
        if (sensitivity == null) sensitivity = Sensitivity.READ;
    }

    /**
     * 给模型看的说明 —— **唯一**的合成处。
     *
     * <p>把 {@code whenToUse} 拼进 description，而不是新增一个线上字段：
     * OpenAI 兼容协议的 function 只有 `name/description/parameters` 三个位置，
     * 多写的字段会被上游静默忽略（那等于白写）。所以"何时用"必须落在 description 里 ——
     * 但**在我们内部保持两个字段**，这样编排逻辑能单独读它，而不必解析中文长句。
     */
    public String modelDescription() {
        if (whenToUse == null || whenToUse.isBlank()) return description;
        return description + "\n何时使用：" + whenToUse;
    }

    /** 是否需要在执行前征询用户。 */
    public boolean mayNeedApproval() {
        return sensitivity.mayNeedApproval();
    }
}
