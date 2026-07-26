package com.jujin.agent.analysis;

import com.jujin.agent.data.AgentException;

/**
 * LLM 异常 — LLM API 调用超时、被限流、返回格式错误等。
 */
public class LlmException extends AgentException {
    public LlmException(String message) { super(message); }
    public LlmException(String message, Throwable cause) { super(message, cause); }
}
