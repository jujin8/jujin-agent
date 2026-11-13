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
    int failed,
    /** 给 Agent 的文本；为空时回落到 message（UI 使用 message/data）。 */
    String toolText
) {

    public CommandResult {
        if (status == null) status = ToolStatus.FAILED;
        if (data == null) data = Map.of();
        if (message == null) message = "";
        if (toolText == null) toolText = message;
        if (succeeded < 0) succeeded = 0;
        if (failed < 0) failed = 0;
    }

    /** 兼容只关心 message 的调用；Agent 文本与 message 相同。 */
    public CommandResult(ToolStatus status, Map<String, Object> data, String message,
                         String detail, int succeeded, int failed) {
        this(status, data, message, detail, succeeded, failed, message);
    }

    public static CommandResult ok(Map<String, Object> data, String message) {
        return new CommandResult(ToolStatus.OK, data, message, null, 1, 0, message);
    }

    /** UI 用短消息，Agent 需要完整正文（如导出的 Markdown）。 */
    public static CommandResult ok(Map<String, Object> data, String message, String toolText) {
        return new CommandResult(ToolStatus.OK, data, message, null, 1, 0, toolText);
    }

    public static CommandResult partial(Map<String, Object> data, String message,
                                         int succeeded, int failed) {
        return new CommandResult(ToolStatus.PARTIAL, data, message, null,
            Math.max(0, succeeded), Math.max(0, failed), message);
    }

    public static CommandResult failed(String message) {
        return failed(message, null);
    }

    public static CommandResult failed(String message, String detail) {
        return new CommandResult(ToolStatus.FAILED, Map.of(), message, detail, 0, 1, message);
    }

    /** Agent Tool 适配：同一份结果转成模型可读的文本/状态。 */
    public ToolResult toToolResult() {
        return new ToolResult(status, toolText, succeeded, failed, detail);
    }
}
