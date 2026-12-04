package com.jujin.agent.cloud.runner;

import com.jujin.agent.quant.score.BatchScoringService;
import com.jujin.agent.runtime.job.JobStore;
import com.jujin.agent.runtime.run.RunJobDispatch;
import com.jujin.freeway.ioc.annotation.Inject;

/** batch-score 的 Cloud Worker 领域执行器。 */
public final class BatchCloudJobHandler implements CloudJobHandler {

    private final BatchScoringService batches;
    private final JobStore store;

    @Inject
    public BatchCloudJobHandler(BatchScoringService batches, JobStore store) {
        this.batches = batches;
        this.store = store;
    }

    @Override public String kind() { return BatchScoringService.KIND; }

    @Override
    public void execute(RunJobDispatch.Job job, int attempt) {
        batches.executeQueued(job.runId().value());
    }

    @Override
    public boolean terminal(RunJobDispatch.Job job) {
        return store.get(job.runId().value()).map(JobStore.Job::terminal).orElse(true);
    }

    @Override
    public void fail(RunJobDispatch.Job job, String reason) {
        batches.markFailedIfActive(job.runId().value(), reason);
    }

    @Override
    public void onHeartbeat(RunJobDispatch.Job job) {
        // BatchScoringService 在评分结束边界检查 JobStore.isCancelled；
        // 这里保留 hook，后续若评分细化到批次边界可直接接入。
    }
}
