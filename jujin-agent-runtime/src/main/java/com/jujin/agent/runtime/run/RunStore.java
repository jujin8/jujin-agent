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

    /** 所有非终态的 run（只读观察；启动改写请用 {@link #interruptLeftovers}）。 */
    List<RunHandle> nonTerminal();

    /**
     * 启动钩子调用：把残留的非终态 run 一律改写成 {@link RunStatus#INTERRUPTED}。
     *
     * <p><b>为什么是契约方法而不是"容器钩子自己遍历 + finish"</b>：这里是同一个实现内部的
     * 批量动作，实现方最清楚怎么写得安全（先扫描再逐条改写、单条失败不影响其它）。
     * 也避免调用方靠 {@code instanceof 实现类} 去认人 —— 容器返回的往往是接口代理，
     * 那种判断会**静默失效**（2026-11-11 真实踩到：钩子在跑、类型判断永远 false）。
     *
     * @param reason 写进每条 run 的 error，便于事后区分"环境中断"与"诊断失败"
     * @return 被改写的条数（启动日志打这一条就够说明上次有几次没跑完）
     */
    int interruptLeftovers(String reason);

    /** 供实现内部换算时间；测试可注入固定时钟。 */
    default Instant now() {
        return Instant.now();
    }
}
