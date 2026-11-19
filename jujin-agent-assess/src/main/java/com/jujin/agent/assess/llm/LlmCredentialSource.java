package com.jujin.agent.assess.llm;

/**
 * LLM 密钥的账户解析端口 —— 账户自己的 key 优先，未配置时由实现方回落到全局。
 *
 * <p>由 app 层实现（账户密钥库 + `SymbolSource`）；assess 层只认识这个接口，
 * 不依赖任何账户存储。返回 {@code null}/空串表示**该账户与全局都没有**，
 * 调用方继续用构造期注入的全局 key（最终为空时由门控/健康检查报未配置）。
 */
@FunctionalInterface
public interface LlmCredentialSource {

    /** @param accountId 可为 null（无账户上下文）= 只查全局 */
    String resolve(String accountId);
}
