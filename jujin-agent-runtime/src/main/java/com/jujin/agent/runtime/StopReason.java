package com.jujin.agent.runtime;

/** 循环为什么停下 —— 必须显式，不允许"默默结束"。 */
public enum StopReason {
    /** 模型给出最终文本、不再要求工具（正常结束）。 */
    MODEL_DONE,
    /** 触到轮数上限（防止模型无限自我循环烧钱）。 */
    MAX_TURNS,
    /** 模型调用失败。 */
    MODEL_ERROR,
    /**
     * 异常/中断把这一轮打断了 —— **不是**正常结束。
     *
     * <p>为什么单独一个值：{@link RunSink} 的兜底收尾需要一个诚实的名字。
     * 把"工具抛了 {@code Error}、循环被掀翻"记成 {@code MODEL_DONE} 或
     * {@code MODEL_ERROR} 都是假话 —— 前者让客户端显示成"做完了"，后者指向错的排查方向。
     */
    ABORTED
}
