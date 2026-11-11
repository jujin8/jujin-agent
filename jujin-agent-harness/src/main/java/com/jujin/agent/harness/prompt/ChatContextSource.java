package com.jujin.agent.harness.prompt;

/**
 * 本轮上下文的来源 —— harness 只问一句话："这一轮该告诉模型什么背景？"
 *
 * <h2>为什么是端口，而不是让 harness 直接读画像/记忆</h2>
 * 画像住在 {@code abilities.support.profile}，记忆的写入口径也属于能力层；
 * 而 harness 在依赖链上位于它们**上面**（abilities → harness 不存在，harness → abilities 也不该有）。
 * 让 harness 去 import 具体 store，等于把外壳层绑死在领域实现上 —— 这条线
 * 这个仓库已经踩过（{@code AgentModel} 强转 {@code LlmAgentModel}），并且写进了
 * {@code AgentModel.withDelta} 的注释里。
 *
 * <p>所以：**harness 定义形状，app 在装配处提供实现**。
 * 实现里可以读画像、读记忆、读时钟 —— 那些都是 app 才知道的事。
 */
@FunctionalInterface
public interface ChatContextSource {

    /**
     * @param accountId 当前账户（工具与记忆都按它分区）
     * @param sessionId 当前会话（将来按会话裁剪记忆时用）
     */
    ChatContext forTurn(String accountId, String sessionId);

    /** 什么都不给（离线装配/测试）。日期仍然由 {@link ChatContext#empty()} 兜底。 */
    ChatContextSource EMPTY = (accountId, sessionId) -> ChatContext.empty();
}
