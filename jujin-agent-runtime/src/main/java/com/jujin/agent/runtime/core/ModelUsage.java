package com.jujin.agent.runtime.core;

/**
 * 单次模型响应的 token 用量。
 *
 * <p>cacheCreation/cacheRead 兼容 OpenAI 的 prompt cache 与 Anthropic 的
 * cache_creation_input_tokens/cache_read_input_tokens；未知时保留 0。
 */
public record ModelUsage(long inputTokens, long outputTokens,
                         long cacheCreationTokens, long cacheReadTokens) {

    public static ModelUsage empty() {
        return new ModelUsage(0, 0, 0, 0);
    }

    /** 累加两次调用的用量；负数按 0 计（上游坏字段不能把账单减成负数）。 */
    public ModelUsage plus(ModelUsage other) {
        if (other == null) return this;
        return new ModelUsage(
            inputTokens + Math.max(0, other.inputTokens),
            outputTokens + Math.max(0, other.outputTokens),
            cacheCreationTokens + Math.max(0, other.cacheCreationTokens),
            cacheReadTokens + Math.max(0, other.cacheReadTokens));
    }
}
