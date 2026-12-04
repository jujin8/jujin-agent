package com.jujin.agent.assess.llm;

/** LLM key/provider 的可验证健康状态；与“client 是否构造成功”区分。 */
public record LlmHealth(Status status, int httpStatus, long latencyMs, String detail) {

    public enum Status {
        READY,
        MISSING_KEY,
        INVALID_KEY,
        INSUFFICIENT_BALANCE,
        RATE_LIMITED,
        UNSUPPORTED,
        UNREACHABLE,
        UNKNOWN
    }

    public static LlmHealth unknown(String detail) {
        return new LlmHealth(Status.UNKNOWN, 0, 0, detail);
    }
}
