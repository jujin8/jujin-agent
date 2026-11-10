package com.jujin.agent.runtime.tool;

/**
 * 工具在时限内没有返回。
 *
 * <p>它是 {@link RuntimeException} 而不是 {@link Error}：循环对它的处理与"工具执行失败"完全一样 ——
 * 以工具结果的形式**回灌给模型**，让模型自己换更小的范围或换一种查法。
 * 上抛会把"一次超时"变成"整轮对话失败"，那正是我们要避免的。
 */
public class ToolTimeoutException extends RuntimeException {

    private final String toolName;
    private final long timeoutMs;

    public ToolTimeoutException(String toolName, long timeoutMs) {
        super("工具 " + toolName + " 超过 " + timeoutMs + "ms 没有返回，已中止（它可能仍在后台运行）");
        this.toolName = toolName;
        this.timeoutMs = timeoutMs;
    }

    public String toolName() {
        return toolName;
    }

    public long timeoutMs() {
        return timeoutMs;
    }
}
