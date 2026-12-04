package com.jujin.agent.assess.llm;

/** 三档 LLM 客户端；账户可以分别覆盖 fast / deep，thinking 沿用 deep。 */
public enum LlmTier {
    FAST,
    DEEP,
    THINKING
}
