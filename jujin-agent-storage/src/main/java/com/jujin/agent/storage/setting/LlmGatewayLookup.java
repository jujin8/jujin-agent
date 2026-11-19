package com.jujin.agent.storage.setting;

/**
 * 账户生效的 LLM 网关查询 —— 给"抓取复用 LLM key"的安全判定用。
 *
 * <p>抓取只允许在 **LLM 网关是 DeepSeek 官方** 时复用 LLM key。账户可以覆盖网关后，
 * 必须按**账户生效的 base URL** 判断，否则会把账户 key 发到与账户网关无关的
 * DeepSeek 域名。返回空/未实现时调用方回落全局 `LLM_BASE_URL`。
 */
@FunctionalInterface
public interface LlmGatewayLookup {

    /** @param accountId 可为 null（无账户上下文） */
    String effectiveBaseUrl(String accountId);
}
