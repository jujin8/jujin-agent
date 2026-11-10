package com.jujin.agent.runtime.run;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * run 的持久化端口 —— **runtime 只定义契约，不认识存储**（实现放在 storage）。
 *
 * <p>为什么是一个"只有几个方法"的端口而不是"作业框架"：
 * `quant.backtest.BacktestJobService` 已经在跑同一套形状（{@code submit → Accepted(runId) | Rejected}、
 * {@code status(runId)}、进度登记）。这次**不抽公共基类** —— 等第三个消费者出现再说。
 *
 * <h2>实现必须守住的三件事</h2>
 * <ol>
 *   <li><b>终态不可回退</b>：{@link #finish} 收到非法迁移时拒绝（用 {@link RunStatus#canMoveTo}），
 *       而不是覆盖。一个失败之后又被改成"成功"的账本，比没有账本更糟。</li>
 *   <li><b>重启不撒谎</b>：{@link #nonTerminal()} 让启动钩子把残留的 {@code QUEUED/RUNNING}
 *       改写成 {@link RunStatus#INTERRUPTED} —— 不能让界面上挂着一个"进行中 3 天"的 run。</li>
 *   <li><b>写入原子</b>：同一份 run 文件中途半写、进程挂掉，下次必须读得出来或明确读不出，
 *       不能读出一个字段错位的半成品。</li>
 * </ol>
 */
public interface RunStore {

    /**
     * 落一条新 run（{@link RunStatus#QUEUED}）。
     *
     * @param kind      领域标识（{@code diagnosis.full}），runtime 不做白名单
     * @param accountId 归属账户
     * @param title     人读标题
     */
    RunHandle create(String kind, String accountId, String title);

    /** {@code QUEUED → RUNNING}。已经是 RUNNING 时幂等。 */
    void markRunning(RunId id);

    /**
     * 记一次进度。步骤名与已完成步数是**事实**，剩余时间是**猜测** —— 这里只收事实。
     */
    void progress(RunId id, String step, int stepsDone);

    /**
     * 落终态。
     *
     * @param status 只接受终态；{@link RunStatus#FAILED} 时 {@code error} 必须非空
     * @throws IllegalStateException 迁移非法（已终态、或 QUEUED 直接到 RUNNING 之外的乱跳）
     */
    void finish(RunId id, RunStatus status, String summary, String error);

    /** 读一条；不存在返回空（**不抛**：查询是高频路径，缺失是常态）。 */
    Optional<RunHandle> get(RunId id);

    /** 某账户最近的 run（新在前），用于工具查询与界面列表。 */
    List<RunHandle> recent(String accountId, int limit);

    /** 所有非终态的 run —— 启动钩子用它把残留改写成 {@link RunStatus#INTERRUPTED}。 */
    List<RunHandle> nonTerminal();

    /** 供实现内部换算时间；测试可注入固定时钟。 */
    default Instant now() {
        return Instant.now();
    }
}
