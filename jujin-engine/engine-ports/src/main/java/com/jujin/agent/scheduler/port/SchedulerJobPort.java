package com.jujin.agent.scheduler.port;

import java.util.List;
import java.util.Optional;

/**
 * 基础设施任务的**任务级互斥 + run 账本**。
 *
 * <p>leader 租约有一个固有窗口：旧 leader 网络分区/长 GC 后租约过期，新 leader
 * 接管时旧任务可能还在跑。collect/batch/cleanup 有部分写，不能假设"重跑就幂等"，
 * 所以每个任务执行前还要抢一把 job lock；run 账本让 `/api/scheduler` 能看到
 * 跨副本的最近执行结果。
 */
public interface SchedulerJobPort {

    /** 抢到任务锁才返回 true；另一副本持有未过期的锁时返回 false。 */
    boolean tryStart(String job, String runId, String owner, long ttlMs);

    /** 执行中续租；失败说明锁可能已被接管。 */
    boolean renew(String job, String owner, long ttlMs);

    /** 写完 run 结果并释放锁（只释放自己持有的那把）。 */
    void finish(String job, String runId, String owner, String status, String error);

    /** 某个任务最近一次 run。 */
    Optional<Run> latest(String job);

    /** 跨任务最近 run（按开始时间倒序）。 */
    List<Run> recent(int limit);

    /** 一次任务运行的持久化快照。{@code finishedAt == null} 表示仍在运行。 */
    record Run(String job, String runId, String owner, long startedAt, Long finishedAt,
               String status, String error) {
    }
}
