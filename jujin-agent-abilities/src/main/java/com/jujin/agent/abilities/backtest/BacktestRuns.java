package com.jujin.agent.abilities.backtest;

import com.jujin.freeway.ioc.annotation.Inject;

import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 回测运行登记表 —— **提交即返回**形态的那一半。
 *
 * <p><b>为什么必须异步（实测决定，不是偏好）</b>：一次 64 个交易日的回测实测 **303 秒**。
 * 按线性外推：1 年 ≈ 20 分钟，2 年 ≈ 40 分钟。同步形态下，
 * HTTP 客户端在 7 分钟就超时断开，而服务端还在跑 —— 用户既拿不到结果，也不知道它在跑。
 *
 * <p>所以 `run_backtest` 必须"起跑即返回 runId"，结果另查。这也正是之前给自己定的判据：
 * **单次回测 P95 > 3 分钟 → 升到提交-查询形态**。
 *
 * <p><b>为什么表在内存</b>：runId 是一个**运行句柄**，不是业务数据。
 * 进程重启后旧句柄失效、让用户重跑，比"查到一个三天前的半成品"更清楚。
 */
public final class BacktestRuns {

    /** 单次运行的状态。 */
    public enum State { RUNNING, DONE, FAILED }

    /**
     * 一次运行的快照。
     *
     * @param runId   句柄
     * @param state   运行中 / 完成 / 失败
     * @param summary 完成时为格式化指标，失败时为原因
     */
    public record Run(String runId, State state, String strategyId, String from, String to,
                      int progressPercent, String summary, Instant startedAt, long elapsedMs) {}

    private final Map<String, Run> runs = new ConcurrentHashMap<>();
    private final AtomicLong seq = new AtomicLong();

    @Inject
    public BacktestRuns() {}

    /** 分配一个新 runId（形如 {@code bt-3}，短且人可读）。 */
    public String nextId() {
        return "bt-" + seq.incrementAndGet();
    }

    public void put(Run run) {
        if (run != null && run.runId() != null) runs.put(run.runId(), run);
    }

    public Run get(String runId) {
        return runId == null ? null : runs.get(runId);
    }

    /** 更新进度（不改变其余字段）。 */
    public void progress(String runId, int percent) {
        runs.computeIfPresent(runId, (k, r) -> new Run(r.runId(), r.state(), r.strategyId(),
            r.from(), r.to(), percent, r.summary(), r.startedAt(), r.elapsedMs()));
    }

    /** 完成/失败收尾。 */
    public void finish(String runId, State state, String summary, long elapsedMs) {
        runs.computeIfPresent(runId, (k, r) -> new Run(r.runId(), state, r.strategyId(),
            r.from(), r.to(), state == State.DONE ? 100 : r.progressPercent(),
            summary, r.startedAt(), elapsedMs));
    }

    /** 运行中的数量（观测用）。 */
    public long runningCount() {
        return runs.values().stream().filter(r -> r.state() == State.RUNNING).count();
    }

    /** 清理已结束的旧记录（避免长跑进程无界增长）。 */
    public void evictFinished() {
        runs.values().removeIf(r -> r.state() != State.RUNNING);
    }
}
