package com.jujin.agent.data;

/**
 * Agent 基础异常 — 所有领域异常的父类。
 *
 * <p>用于统一错误处理，让上层（HTTP handler、CLI）能区分
 * "可恢复的降级" vs "需要暴露给用户的错误" vs "内部技术故障"。
 */
public class AgentException extends RuntimeException {
    public AgentException(String message) { super(message); }
    public AgentException(String message, Throwable cause) { super(message, cause); }
}
