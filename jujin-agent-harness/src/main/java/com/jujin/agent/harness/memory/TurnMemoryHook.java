package com.jujin.agent.harness.memory;

import com.jujin.agent.runtime.core.AgentMessage;

import java.util.List;

/**
 * 一轮结束后的**记忆沉淀口** —— 把"这轮聊了什么"变成"以后还记得什么"。
 *
 * <h2>为什么是端口，不是直接调 LLM</h2>
 * harness 不依赖 assess（依赖方向是 abilities → assess，harness 只碰 runtime/storage）。
 * 而"提炼值得记住的事实"必然要调模型。所以这里只留形状：
 * **谁来实现、用哪个模型、要不要跑，都由装配层决定**。
 *
 * <h2>为什么是"每轮最多调一次"</h2>
 * 抽取是**旁路**：它不该拖慢回答，也不该在模型已经调了 8 次工具之后再烧一次 token。
 * 调用方（{@code TurnExecution}）在虚拟线程里异步调用，失败只记日志。
 *
 * <p>实现必须**幂等且可重复**：同一条对话被跑两遍不该产生两条记忆
 * （{@code AgentMemoryStore.remember} 自带按规范化正文去重）。
 */
@FunctionalInterface
public interface TurnMemoryHook {

    /**
     * @param accountId  账户（记忆按账户分区）
     * @param sessionId  会话（仅用于日志与将来的按会话裁剪）
     * @param transcript 本轮完整消息（含 user/assistant/tool）
     */
    void afterTurn(String accountId, String sessionId, List<AgentMessage> transcript);

    /** 不沉淀（离线装配/测试默认）。 */
    TurnMemoryHook NONE = (accountId, sessionId, transcript) -> { };
}
