package com.jujin.agent.analysis;

import com.jujin.agent.data.AgentException;

/**
 * 诊断异常 — 诊断流程中的不可恢复错误（LLM 调用失败、图加载失败等）。
 */
public class DiagnosisException extends AgentException {
    public DiagnosisException(String message) { super(message); }
    public DiagnosisException(String message, Throwable cause) { super(message, cause); }
}
