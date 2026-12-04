package com.jujin.agent.harness.loop;

/**
 * 一轮被**拒绝**的原因 —— 结构化，不是文案。
 *
 * <h2>为什么要分类</h2>
 * 之前只有一句 "BUSY"，客户端拿到 409 只能"等一会儿再试"。但实际上有两种完全不同的拒绝：
 * <ul>
 *   <li>{@link #BUSY} —— 有事在跑，**稍后重试就会成功**</li>
 *   <li>{@link #NOT_DEFERRABLE} —— 这类输入**不能排队**（程序触发的轮次有自己的重试节奏），
 *       重试没有意义</li>
 * </ul>
 * 把两者混成一句"忙"，客户端要么白白重试，要么该重试时不敢重试。
 *
 * <p>参考实现里这一点是一致的：solon-ai 的 {@code BusyPolicy.deferOrReject} 为
 * "程序轮次 / 带附件 / 不可保存作用域" 各给了一个专属原因；cindy 的 steer 回落也带
 * {@code NO_ACTIVE_TURN / STEER_UNSUPPORTED / INPUT_BOUNDARY_BUSY / STEER_UNCERTAIN}。
 *
 * <p>本枚举会随"积压（排队）"落地而扩展：那时 {@code BUSY} 会分叉成"已排队"与"拒绝"。
 */
public enum RejectReason {

    /** 同一会话已有一轮在跑。可重试。 */
    BUSY,

    /**
     * 该类输入不可排队。
     *
     * <p>典型是**程序触发的轮次**（定时任务）：它由调度器按自己的节奏重试，
     * 替它排队只会让同一任务在队列里堆叠；而交互式输入恰恰应该排队。
     */
    NOT_DEFERRABLE,

    /** 会话有未处理的 HITL 审批：必须先决策/过期，不能开新回合。 */
    APPROVAL_PENDING
}
