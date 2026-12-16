package com.jujin.agent.quant.precompute;

import com.jujin.agent.runtime.job.JobStore;

import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 预计算的运行锁与进度快照 —— 外部轮询看到的"正在跑什么、跑到哪"的唯一来源。
 *
 * <p>从 {@link FactorPrecomputeService} 抽出。它有三个消费者（/api/precompute/status、
 * 提交入口的 409 判定、回测侧"运行中就别实时补算"），任何一个看走眼都会导致重复起跑
 * 或进度条卡死；集中在一个类里，锁与落盘只走一条路径。
 */
final class PrecomputeJobProgress {

    /** CAS 认领 — 旧 check-then-set 允许两个批次同时起跑（BatchScoringService 已是正确示范）。 */
    private static final AtomicBoolean RUNNING = new AtomicBoolean(false);

    private final JobStore jobs;
    private volatile int progressTotal = 0;
    private volatile int progressDone = 0;
    private volatile int progressBatch = 0;
    private volatile String progressPhase = "idle"; // idle / market-ctx / factors / writing / done
    private volatile String currentJobId;
    private volatile String nextJobId;
    private volatile boolean jobFailed;

    PrecomputeJobProgress(JobStore jobs) {
        this.jobs = jobs;
    }

    /** CAS 认领全局运行锁；失败方拿到的是响亮的 409 素材。 */
    void claim(String what) {
        if (!RUNNING.compareAndSet(false, true)) {
            throw new IllegalStateException(what + "正在运行中，请等待完成后再试");
        }
    }

    static boolean isRunning() { return RUNNING.get(); }

    /** Worker 执行 queue job 时指定同一个 job id；local inline 不调用。 */
    void useNextJobId(String jobId) {
        this.nextJobId = jobId;
    }

    void clearNextJobId() {
        this.nextJobId = null;
    }

    void start(String mode, LocalDate from, LocalDate to) {
        jobFailed = false;
        currentJobId = nextJobId != null ? nextJobId
            : "precompute-" + System.currentTimeMillis();
        nextJobId = null;
        persistJob(JobStore.RUNNING, mode + " " + from + "→" + to);
    }

    void phase(String phase) {
        progressPhase = phase;
    }

    void reset(int totalStocks) {
        progressTotal = totalStocks;
        progressDone = 0;
    }

    /** 算完若干只：更新计数并落盘（每 100 只调用一次）。 */
    void progressed(int doneStocks) {
        progressDone = doneStocks;
        progressBatch = doneStocks * 100 / progressTotal;
        persistProgress();
    }

    int totalStocks() { return progressTotal; }

    int percent() { return progressBatch; }

    void completedAll() {
        progressDone = progressTotal;
        progressBatch = 100;
    }

    void fail() {
        jobFailed = true;
    }

    /** 结束本次运行：落终态并释放全局锁（调用方还要复位自己的冻结/缓存开关）。 */
    void finish() {
        try {
            if (currentJobId != null) {
                persistJob(jobFailed ? JobStore.FAILED : JobStore.DONE, progressPhase);
            }
        } finally {
            currentJobId = null;
            jobFailed = false;
            RUNNING.set(false);
        }
    }

    /** 当前进度快照（跨副本优先读 JobStore 的最近一条）。 */
    PrecomputeProgress progress() {
        if (jobs != null && currentJobId == null) {
            var job = jobs.latest("precompute");
            if (job.isPresent()) {
                var j = job.get();
                var d = j.data();
                String phase = String.valueOf(d.getOrDefault("phase", j.message()));
                int total = ((Number) d.getOrDefault("total", 0)).intValue();
                int done = ((Number) d.getOrDefault("done", 0)).intValue();
                int pct = ((Number) d.getOrDefault("pct", j.percent())).intValue();
                return new PrecomputeProgress(JobStore.RUNNING.equals(j.state()), phase, total, done, pct);
            }
        }
        return new PrecomputeProgress(RUNNING.get(), progressPhase,
            progressTotal, progressDone, progressBatch);
    }

    void persistProgress() {
        if (currentJobId == null) return;
        persistJob(JobStore.RUNNING, progressPhase);
    }

    private void persistJob(String state, String message) {
        if (jobs == null || currentJobId == null) return;
        int pct = progressTotal <= 0 ? progressBatch : Math.min(100, progressDone * 100 / progressTotal);
        var data = new LinkedHashMap<String, Object>();
        data.put("phase", progressPhase);
        data.put("total", progressTotal);
        data.put("done", progressDone);
        data.put("pct", pct);
        jobs.save(new JobStore.Job(currentJobId, "precompute", state, pct,
            message, data, System.currentTimeMillis(), 0));
    }
}
