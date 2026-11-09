package com.jujin.agent.runtime;

import java.util.List;

/**
 * 模型端口 —— 循环只依赖这一个接口。
 *
 * <p>为什么是端口而不是直接用 {@code LlmClient}：循环的正确性（工具调用对齐、错误回灌、
 * 轮数上限、停止条件）应该能**离线单测**，不需要网络也不需要真模型。
 * 领域模块实现本接口即可（{@code LlmClient} → {@code AgentModel} 的适配在 analyst 侧）。
 */
public interface AgentModel {

    /**
     * 基于完整历史与可用工具，给出下一步。
     *
     * @param history 到目前为止的完整对话（含工具结果）
     * @param tools   本回合可用的工具声明（顺序稳定，便于提示词缓存命中）
     * @return 模型的一次响应
     * @throws Exception 模型调用失败（循环会终止并报 {@link StopReason#MODEL_ERROR}，不吞）
     */
    AgentTurn next(List<AgentMessage> history, List<ToolSpec> tools) throws Exception;
}
