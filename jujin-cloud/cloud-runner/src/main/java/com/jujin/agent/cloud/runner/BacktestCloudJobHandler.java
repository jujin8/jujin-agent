package com.jujin.agent.cloud.runner;

import com.jujin.agent.quant.backtest.BacktestJobService;
import com.jujin.agent.runtime.job.JobStore;
import com.jujin.agent.runtime.run.RunJobDispatch;
import com.jujin.freeway.ioc.annotation.Inject;

/** backtest 的 Cloud Worker 领域执行器；计算与 local inline 共用 BacktestJobService。 */
public final class BacktestCloudJobHandler implements CloudJobHandler {

    private final BacktestJobService jobs;
    private final JobStore store;

    @Inject
    public BacktestCloudJobHandler(BacktestJobService jobs, JobStore store) {
        this.jobs = jobs;
        this.store = store;
    }

    @Override public String kind() { return BacktestJobService.KIND; }

    @Override
    public void execute(RunJobDispatch.Job job, int attempt) {
        jobs.executeQueued(job.runId().value(), BacktestJobService.decodeRequest(job.payload()));
    }

    @Override
    public boolean terminal(RunJobDispatch.Job job) {
        return store.get(job.runId().value()).map(JobStore.Job::terminal).orElse(true);
    }

    @Override
    public void fail(RunJobDispatch.Job job, String reason) {
        jobs.markFailedIfActive(job.runId().value(), reason);
    }

    @Override
    public void onHeartbeat(RunJobDispatch.Job job) {
        // BacktestJobService 在逐交易日循环里检查 JobStore.isCancelled；
        // 这里把本地取消集合也置位，供非 JobStore 测试路径/快速收尾。
        if (store.get(job.runId().value())
                .map(j -> JobStore.CANCELLED.equals(j.state())).orElse(false)) {
            jobs.cancel(job.runId().value());
        }
    }
}
