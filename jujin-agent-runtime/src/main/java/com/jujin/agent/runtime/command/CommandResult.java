package com.jujin.agent.runtime.command;

import com.jujin.agent.runtime.core.ToolStatus;
import com.jujin.agent.runtime.tool.ToolResult;

import java.util.Map;

/**
 * 命令执行结果 —— **结构化数据给 UI，文本给 Agent**。
 *
 * <p>这是与 {@link ToolResult} 的关键区别：ToolResult 的 text 面向模型，
 * 按钮/TUI 需要 data 做表格与状态展示。两者由同一个执行体产生，避免两套结果口径。
 */
public record CommandResult(
    ToolStatus status,
    Map<String, Object> data,
    String message,
    String detail,
    int succeeded,
    int failed
) {

    public CommandResult {
        if (status == null) status = ToolStatus.FAILED;
        if (data == null) data = Map.of();
        if (message == null) message = "";
        if (succeeded < 0) succeeded = 0;
        if (failed < 0) failed = 0;
    }

    public static CommandResult ok(Map<String, Object> data, String message) {
        return new CommandResult(ToolStatus.OK, data, message, null, 1, 0);
    }

    public static CommandResult partial(Map<String, Object> data, String message,
                                         int succeeded, int failed) {
        return new CommandResult(ToolStatus.PARTIAL, data, message, null,
            Math.max(0, succeeded), Math.max(0, failed));
    }

    public static CommandResult failed(String message) {
        return failed(message, null);
    }

    public static CommandResult failed(String message, String detail) {
        return new CommandResult(ToolStatus.FAILED, Map.of(), message, detail, 0, 1);
    }

    /** Agent Tool 适配：同一份结果转成模型可读的文本/状态。 */
    public ToolResult toToolResult() {
        return new ToolResult(status, message, succeeded, failed, detail);
    }
}
