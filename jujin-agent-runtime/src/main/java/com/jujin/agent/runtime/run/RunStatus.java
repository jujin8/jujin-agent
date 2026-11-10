package com.jujin.agent.runtime.run;

/**
 * 一次长任务的七个状态。
 *
 * <h2>为什么是七个，而不是"成功/失败"两个</h2>
 * 因为**每一对"看起来一样"的结局，对使用者和排查者都完全不同**：
 *
 * <table>
 *   <tr><th>容易混的两态</th><th>为什么必须分开</th></tr>
 *   <tr><td>{@link #QUEUED} / {@link #RUNNING}</td>
 *       <td>"在排队"与"在跑"是两个事实：前者快好了也可能还要等很久，后者已经在烧钱</td></tr>
 *   <tr><td>{@link #CANCELLED} / {@link #INTERRUPTED}</td>
 *       <td>自己停的是决定（用户或无人值守策略），环境弄死的是事故（进程重启/崩溃）</td></tr>
 *   <tr><td>{@link #SKIPPED} / {@link #FAILED}</td>
 *       <td>前者**根本没启动**（前置检查拦下），后者启动后挂了。把"没跑"说成"失败"会让人去查一个不存在的问题</td></tr>
 * </table>
 *
 * <p>判断依据来自两处核对过的实现：cindy 的定时任务 run 是 6 态
 * （{@code running/success/failed/aborted/interrupted/skipped}），子代理 run 是 5 态
 * （{@code queued/running/completed/failed/stopped}）；它的 steer（插话）三态则是
 * 「做成了 / 没做成但还在队里（带原因）/ 已经不在队里」。本项目把两侧合并成七态 ——
 * **每个"没做成"都带原因**，这条原理不变。
 *
 * <h2>迁移规则</h2>
 * 只允许 {@code QUEUED → RUNNING → 终态}，以及 {@code QUEUED → 终态}（没轮到就结束）。
 * **终态不可再变**：一个 run 失败之后又被改成"成功"，等于账本会说谎。
 */
public enum RunStatus {

    /** 已提交，等待执行（线程/预算/前置条件）。**与 {@link #RUNNING} 严格区分。** */
    QUEUED,

    /** 正在执行。 */
    RUNNING,

    /** 正常完成（是否有业务结论由调用方看 summary，状态只表示"跑完了且没报错"）。 */
    SUCCEEDED,

    /** 启动后出错。{@code error} 必须非空 —— 只说"失败"不说原因的记录没有价值。 */
    FAILED,

    /** 主动取消：用户点了停止，或无人值守策略拒绝。 */
    CANCELLED,

    /** 环境中断：进程重启/崩溃时残留的非终态，由启动钩子统一改写。**不假装还在跑。** */
    INTERRUPTED,

    /** 前置检查拦下，**根本没有启动**（市场休市 / 数据不全 / 同一标的已有在跑的 run）。 */
    SKIPPED;

    /** 是否终态。终态不可再迁移。 */
    public boolean terminal() {
        return this != QUEUED && this != RUNNING;
    }

    /**
     * 是否"真的跑过"。
     *
     * <p>{@link #SKIPPED} 是 false：它没启动。UI 与工具输出据此区分
     * "这次没做成因为没开始"与"开始了但结果不好"。
     */
    public boolean executed() {
        return this == SUCCEEDED || this == FAILED;
    }

    /** 合法迁移判定。实现方在 {@code finish()} 里调用它，避免"终态诈尸"。 */
    public boolean canMoveTo(RunStatus next) {
        if (next == null) return false;
        return switch (this) {
            case QUEUED -> next == RUNNING || next.terminal();
            case RUNNING -> next.terminal();
            default -> false;          // 终态 → 任何状态都非法
        };
    }
}
