package com.jujin.agent.cloud.runner;

import com.jujin.agent.quant.precompute.FactorPrecomputeService;
import com.jujin.agent.runtime.job.JobStore;
import com.jujin.agent.runtime.run.RunJobDispatch;
import com.jujin.freeway.ioc.annotation.Inject;

import java.time.LocalDate;

/** precompute 的 Cloud Worker 领域执行器。 */
public final class PrecomputeCloudJobHandler implements CloudJobHandler {

    private final FactorPrecomputeService precompute;
    private final JobStore store;

    @Inject
    public PrecomputeCloudJobHandler(FactorPrecomputeService precompute, JobStore store) {
        this.precompute = precompute;
        this.store = store;
    }

    @Override public String kind() { return "precompute"; }

    @Override
    public void execute(RunJobDispatch.Job job, int attempt) {
        var p = job.payload();
        String mode = p.getOrDefault("mode", "all");
        String from = p.get("from");
        String to = p.get("to");
        if (from == null || to == null) {
            throw new IllegalArgumentException("precompute payload 缺少 from/to");
        }
        precompute.executeQueued(job.runId().value(), mode,
            LocalDate.parse(from), LocalDate.parse(to));
    }

    @Override
    public boolean terminal(RunJobDispatch.Job job) {
        // precompute 的领域 job 状态与 queue runId 对齐；缺失时不能误判成功。
        return store.get(job.runId().value()).map(JobStore.Job::terminal).orElse(false);
    }

    @Override
    public void fail(RunJobDispatch.Job job, String reason) {
        precompute.markFailedIfActive(job.runId().value(), reason);
    }
}
