package com.jujin.agent.analyst.core;

/**
 * 客户端断线中止信号 — SSE 监听器在写失败（{@link java.io.IOException}）时抛出，
 * 通知诊断引擎停止继续烧 LLM。
 *
 * <p>继承 {@link IllegalStateException} 是刻意的：Freeway 流程引擎对任务/条件
 * 执行中的 {@code IllegalStateException}/{@code IllegalArgumentException} 原样
 * 透传（配置错误语义），而其它 {@link Throwable} 会被包成 {@code FlowException}
 * 记为节点失败。因此本异常能中止整图 eval（直抛或经并行分支错误收集后上浮），
 * 调用方以 {@code isClientGone(cause链)} 判定后静默返回即可。
 */
public final class ClientDisconnectedException extends IllegalStateException {

    public ClientDisconnectedException() {
        super("SSE client disconnected");
    }

    public ClientDisconnectedException(Throwable cause) {
        super("SSE client disconnected", cause);
    }

    /**
     * 异常链是否由客户端断开引起 — 引擎可能直抛（顺序路径）或包一层上浮
     * （并行分支错误收集），走 cause 链判定，两者都覆盖。
     */
    public static boolean causedBy(Throwable e) {
        for (var t = e; t != null; t = t.getCause()) {
            if (t instanceof ClientDisconnectedException) return true;
        }
        return false;
    }
}
