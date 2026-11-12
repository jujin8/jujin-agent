package com.jujin.agent.runtime.core;

/**
 * 一次工具调用的**结构化结果状态**。
 *
 * <p>为什么不能只用 {@code ok=true/false}：
 * <ul>
 *   <li><b>部分成功</b>（批量刷新 2 只成功 / 1 只失败）既不是全成功，也不是全失败；</li>
 *   <li><b>审批未执行</b>（ASK/DENY）不是工具失败 —— 它根本没跑；</li>
 *   <li>语义失败（"没有找到"）在传输层是成功返回，ok=true 掩盖了它。</li>
 * </ul>
 *
 * <p>状态只描述**执行结果**，不改变模型看到的文本；文本仍是工具自己写的自然语言。
 */
public enum ToolStatus {
    /** 全部成功。 */
    OK,
    /** 执行了，但只有部分成功（succeeded / failed 计数有意义）。 */
    PARTIAL,
    /** 执行失败（异常、超时、未知工具、缺参数、工具自己返回 FAILED）。 */
    FAILED,
    /** 被审批闸拦下，等用户确认；**没有执行**。 */
    NEEDS_APPROVAL,
    /** 被审批策略拒绝；**没有执行**。 */
    DENIED
}
