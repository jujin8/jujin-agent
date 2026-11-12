package com.jujin.agent.runtime.tool;

import com.jujin.agent.runtime.core.ToolStatus;

/**
 * 工具执行结果 —— **结构化状态 + 给模型看的文本**。
 *
 * <p>文本保持原样回灌（模型只认自然语言）；状态给循环、遥测和守卫用。
 * 工具只有 {@link Tool#invoke} 一个执行入口；纯文本工具在实现里把文本包成
 * {@link ToolStatus#OK}，有失败/部分成功语义的工具显式返回其他状态。
 *
 * @param status    执行状态
 * @param text      给模型看的文本（非 null）
 * @param succeeded 成功的子操作数（单操作 OK 记 1；PARTIAL 时是真实计数）
 * @param failed    失败的子操作数（单操作 FAILED 记 1；PARTIAL 时是真实计数）
 * @param detail    可选的补充说明（错误原因 / 统计口径），可为 null
 */
public record ToolResult(ToolStatus status, String text, int succeeded, int failed, String detail) {

    public ToolResult {
        if (status == null) status = ToolStatus.FAILED;
        if (text == null) text = "";
        if (succeeded < 0) succeeded = 0;
        if (failed < 0) failed = 0;
    }

    /** 单操作成功。 */
    public static ToolResult ok(String text) {
        return new ToolResult(ToolStatus.OK, text, 1, 0, null);
    }

    /** 部分成功：succeeded / failed 是真实子操作计数。 */
    public static ToolResult partial(String text, int succeeded, int failed) {
        return new ToolResult(ToolStatus.PARTIAL, text, succeeded, failed, null);
    }

    /** 单操作失败。 */
    public static ToolResult failed(String text) {
        return new ToolResult(ToolStatus.FAILED, text, 0, 1, null);
    }

    /**
     * 按子操作计数推导状态：全成 `OK`、全败 `FAILED`、混合 `PARTIAL`。
     *
     * <p>批量工具（刷新 N 只 / 体检 N 只 / 重算 N 个因子）用这个，
     * 不要自己再写一遍 if/else —— "0 成功 0 失败"按 OK 处理（无事可做）。
     */
    public static ToolResult counts(String text, int succeeded, int failed) {
        if (failed <= 0) return new ToolResult(ToolStatus.OK, text, Math.max(0, succeeded), 0, null);
        if (succeeded <= 0) return new ToolResult(ToolStatus.FAILED, text, 0, failed, null);
        return new ToolResult(ToolStatus.PARTIAL, text, succeeded, failed, null);
    }

    /** 被审批闸拦下，等用户确认；没有执行。 */
    public static ToolResult needsApproval(String text) {
        return new ToolResult(ToolStatus.NEEDS_APPROVAL, text, 0, 0, null);
    }

    /** 被策略拒绝；没有执行。 */
    public static ToolResult denied(String text) {
        return new ToolResult(ToolStatus.DENIED, text, 0, 0, null);
    }

    /** 是否算"执行了"（OK / PARTIAL；审批与失败都不算）。 */
    public boolean executed() {
        return status == ToolStatus.OK || status == ToolStatus.PARTIAL;
    }
}
