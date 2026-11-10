package com.jujin.agent.runtime.event;

/**
 * 会话事件的**分组** —— 客户端按组做状态机，而不是按具体类型名。
 *
 * <h2>为什么需要分组</h2>
 * 没有分组时，每加一个事件类型，Web / TUI / CLI 三个客户端都要改一次
 * （"这个词算正文还是算进度？"）。分组把问题变成一次性的：组是封闭的（下面这六个），
 * 新类型挂到已有组上，客户端不用动。
 *
 * <p>这与 solon-ai 的 {@code ChatEventGroup} 是同一思路：**类型绑定组，订阅方 switch 组**。
 *
 * <h2>分组语义</h2>
 * <ul>
 *   <li>{@link #LIFECYCLE} —— 一轮的开始/结束/状态迁移。**不可被过滤**：
 *       客户端据此知道"这轮完了"，丢了就永远转圈。</li>
 *   <li>{@link #STEP} —— 一轮内部的步骤边界（一次模型响应）。用于进度与计时。</li>
 *   <li>{@link #TOOL} —— 工具调用的开始/结束。成对出现，客户端据此显示"正在调 X"。</li>
 *   <li>{@link #TEXT} —— 正文（完整消息 / 增量）。</li>
 *   <li>{@link #PROGRESS} —— 业务自定义进度（预计算到第几天、诊断到第几个节点）。
 *       类型名开放，由调用方给（{@code progress(type, data)}）。</li>
 * </ul>
 */
public enum EventGroup {
    LIFECYCLE,
    STEP,
    TOOL,
    TEXT,
    PROGRESS;

    /**
     * 类型名 → 分组。
     *
     * <p><b>未知类型一律归 PROGRESS</b>：这是刻意的兜底 —— 分组是封闭的，
     * 而进度事件的类型名是开放集合（各能力自己起名）。把未知类型归到 PROGRESS，
     * 最坏是"多显示一条进度"，绝不会被误当成生命周期的终态而让客户端提前收摊。
     */
    public static EventGroup of(String type) {
        var known = SessionEventType.parse(type);
        return known == null ? PROGRESS : known.group();
    }

    /**
     * 该组是否**不可过滤** —— 客户端可以把 PROGRESS/TEXT 降噪丢掉，
     * 但丢 LIFECYCLE 就等于把"这轮结束了"也丢了。
     */
    public boolean required() {
        return this == LIFECYCLE;
    }
}
