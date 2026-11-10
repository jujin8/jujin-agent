package com.jujin.agent.runtime.core;

/**
 * 一次 agent 循环的预算 —— 轮数与单轮工具调用数**只在这里定义**。
 *
 * <p>为什么要集中：这两组数字此前散在两处（{@link AgentLoop} 的默认值、诊断 manager
 * 内循环的常量），改一处漏一处就是"某个入口悄悄多花一倍 token"。
 * 各处语义不同（交互式可以多轮；manager 内循环对齐旧的"3 轮工具 + 1 次收尾"），
 * 所以用命名预设而不是全局唯一值。
 */
public record AgentBudget(int maxTurns, int maxToolCallsPerTurn) {

    /** 交互式对话：一次性任务 1–4 轮，深度分析 8–12 轮已很宽裕。 */
    public static final AgentBudget CHAT = new AgentBudget(12, 8);

    /** 诊断 manager 内循环：对齐旧 chatWithTools 的"3 轮工具 + 1 次收尾"。 */
    public static final AgentBudget MANAGER = new AgentBudget(4, 8);
}
