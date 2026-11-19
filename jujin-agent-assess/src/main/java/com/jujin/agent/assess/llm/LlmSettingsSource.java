package com.jujin.agent.assess.llm;

/**
 * 账户生效的 LLM 端点解析端口 —— 账户配置优先，未配置回落全局。
 *
 * <p>每次调用现算（不缓存），保存账户配置立即生效；实现方在 app 层。
 * 无账户或账户没有覆盖时返回全局默认，调用方据此决定是否复用 baseline client。
 */
@FunctionalInterface
public interface LlmSettingsSource {

    /** @param accountId 可为 null（无账户上下文） */
    LlmEndpoint resolve(String accountId, LlmTier tier);
}
