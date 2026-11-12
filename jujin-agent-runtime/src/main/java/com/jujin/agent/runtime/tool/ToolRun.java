package com.jujin.agent.runtime.tool;

import com.jujin.agent.runtime.core.ToolStatus;

/**
 * 本轮一次工具调用的**结构化记录**（给守卫/遥测用，不进模型上下文）。
 *
 * @param toolCallId 模型发起的调用 id
 * @param toolName   工具名
 * @param status     执行状态
 * @param succeeded  成功子操作数
 * @param failed     失败子操作数
 * @param error      错误摘要（成功时为 null）
 */
public record ToolRun(String toolCallId, String toolName, ToolStatus status,
                      int succeeded, int failed, String error) {
}
