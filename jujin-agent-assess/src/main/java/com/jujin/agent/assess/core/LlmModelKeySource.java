package com.jujin.agent.assess.core;

/**
 * 账户生效的模型键（诊断缓存指纹用）。
 *
 * <p>返回 null 表示**该账户没有覆盖模型/网关**，调用方沿用全局基线键 ——
 * 这样未配置账户的缓存键与旧版本逐字节一致。有覆盖时返回由
 * {@link LlmModelKeys#compose} 生成的生效键。
 */
@FunctionalInterface
public interface LlmModelKeySource {

    String modelKey(String accountId);
}
