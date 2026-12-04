package com.jujin.agent.cloud.runner;

import com.jujin.agent.abilities.diagnosis.DiagnosisRunService;
import com.jujin.agent.runtime.run.RunJobDispatch;
import com.jujin.agent.runtime.run.RunStatus;
import com.jujin.agent.runtime.run.RunStore;
import com.jujin.agent.storage.Market;
import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** diagnosis.full 的领域执行器：解析 payload，调用唯一的 DiagnosisRunService 执行路径。 */
public final class DiagnosisCloudJobHandler implements CloudJobHandler {

    private static final Logger LOG = LoggerFactory.getLogger(DiagnosisCloudJobHandler.class);

    private final DiagnosisRunService diagnoses;
    private final RunStore runs;

    @Inject
    public DiagnosisCloudJobHandler(DiagnosisRunService diagnoses, RunStore runs) {
        this.diagnoses = diagnoses;
        this.runs = runs;
    }

    @Override public String kind() { return DiagnosisRunService.KIND; }

    @Override
    public void execute(RunJobDispatch.Job job, int attempt) {
        var payload = job.payload();
        String code = payload.get("code");
        if (code == null || code.isBlank()) {
            throw new IllegalArgumentException("queue payload 缺少 code");
        }
        Market market;
        try {
            market = Market.valueOf(payload.getOrDefault("market", Market.CN.name())
                .toUpperCase(java.util.Locale.ROOT));
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("queue payload 的 market 非法: " + payload.get("market"), e);
        }
        diagnoses.executeQueued(job.runId(), job.accountId(), code, market, payload.get("style"));
    }

    @Override
    public boolean terminal(RunJobDispatch.Job job) {
        return runs.get(job.runId()).map(h -> h.terminal()).orElse(true);
    }

    @Override
    public void fail(RunJobDispatch.Job job, String reason) {
        var current = runs.get(job.runId()).orElse(null);
        if (current == null || current.terminal()) return;
        try {
            runs.finish(job.runId(), RunStatus.FAILED, null, reason);
        } catch (IllegalStateException ignored) {
            // 用户取消或其它 worker 已抢先落终态，结果作废。
        }
    }

    @Override
    public void onHeartbeat(RunJobDispatch.Job job) {
        if (runs.get(job.runId()).map(h -> h.status() == RunStatus.CANCELLED).orElse(false)) {
            diagnoses.cancel(job.runId(), job.accountId(),
                "跨进程取消：Cloud API 已落 CANCELLED");
        }
    }
}
