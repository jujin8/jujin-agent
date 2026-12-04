package com.jujin.agent.runtime.core;

/** 循环为什么停下 —— 必须显式，不允许"默默结束"。 */
public enum StopReason {
    /** 模型给出最终文本、不再要求工具（正常结束）。 */
    MODEL_DONE,
    /** 触到轮数上限（防止模型无限自我循环烧钱）。 */
    MAX_TURNS,
    /** 模型调用失败。 */
    MODEL_ERROR,
    /** 模型明确拒绝回答（content_filter/refusal），不是系统故障。 */
    REFUSAL,
    /**
     * 模型输出达到 max_tokens 上限，回答可能被截断。
     *
     * <p>不是 {@link #MODEL_DONE}：后者表示模型自己收尾。客户端应展示
     * "未完成/可继续"，而不是把半截回答当成完整结论。
     */
    MAX_TOKENS,
    /**
     * 异常/中断把这一轮打断了 —— **不是**正常结束。
     *
     * <p>为什么单独一个值：{@link RunSink} 的兜底收尾需要一个诚实的名字。
     * 把"工具抛了 {@code Error}、循环被掀翻"记成 {@code MODEL_DONE} 或
     * {@code MODEL_ERROR} 都是假话 —— 前者让客户端显示成"做完了"，后者指向错的排查方向。
     */
    ABORTED,
    /**
     * 上下文压到极限仍超预算 —— **显式失败，不带着残缺信息往下跑**。
     *
     * <p>比"悄悄把中间那段吃掉、让模型基于半截事实下结论"诚实：对股票分析来说，
     * 缺了关键数字的结论比没有结论更危险。
     */
    CONTEXT_OVERFLOW,

    /**
     * 压缩器自身失败（不是“压完仍超预算”）。
     *
     * <p>与 {@link #CONTEXT_OVERFLOW} 分开：前者说明恢复还有希望（下次做有界交接），
     * 后者说明是压缩实现/数据形态出了问题。把两者混成一个 stop 会让排障方向变模糊。
     */
    COMPACT_ERROR,

    /**
     * 等待用户审批：本轮暂停在一批工具调用之前，**没有执行任何待审批工具**。
     *
     * <p>不是失败；恢复时只执行用户批准的精确 tool call，不重放原 user prompt。
     */
    HITL_PENDING
}
