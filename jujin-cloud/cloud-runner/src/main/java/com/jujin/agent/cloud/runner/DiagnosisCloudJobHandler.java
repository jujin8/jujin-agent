package com.jujin.agent.cloud.runner;

import com.jujin.agent.assess.run.DiagnosisRunService;
import com.jujin.agent.runtime.run.RunJobDispatch;
import com.jujin.agent.runtime.run.RunLease;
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
    /** 本进程内已失租的 runId（Runner 顺序执行；key 带 runId 防并发误伤）。 */
    private final java.util.Set<String> leaseLost =
        java.util.concurrent.ConcurrentHashMap.newKeySet();
    /** 本进程正在执行的 runId（heartbeat 与 execute 收尾的竞态保护）。 */
    private final java.util.Set<String> active =
        java.util.concurrent.ConcurrentHashMap.newKeySet();

    @Inject
    public DiagnosisCloudJobHandler(DiagnosisRunService diagnoses, RunStore runs) {
        this.diagnoses = diagnoses;
        this.runs = runs;
    }

    @Override public String kind() { return DiagnosisRunService.KIND; }

    @Override
    public void execute(RunJobDispatch.Job job, RunLease lease) {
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
        String runKey = job.runId().value();
        active.add(runKey);
        try {
            diagnoses.executeQueued(job.runId(), job.accountId(), code, market,
                payload.get("style"), lease, () -> leaseLost.contains(runKey));
        } finally {
            active.remove(runKey);
            leaseLost.remove(runKey);
        }
    }

    @Override
    public void onLeaseLost(RunJobDispatch.Job job) {
        String runKey = job.runId().value();
        if (!active.contains(runKey)) return;
        leaseLost.add(runKey);
        // 只置本地取消信号、不写 runs 共享状态：新 owner 可能已在执行同一个 run。
        diagnoses.signalCancelLocal(job.runId(), job.accountId());
    }

    @Override
    public boolean terminal(RunJobDispatch.Job job) {
        return runs.get(job.runId()).map(h -> h.terminal()).orElse(true);
    }

    @Override
    public void fail(RunJobDispatch.Job job, String reason, RunLease lease) {
        var current = runs.get(job.runId()).orElse(null);
        if (current == null || current.terminal()) return;
        try {
            if (!runs.finishGuarded(job.runId(), RunStatus.FAILED, null, reason, lease)) {
                LOG.info("[cloud-runner] fail skipped, lease lost or run terminal run={}",
                    job.runId());
            }
        } catch (IllegalStateException ignored) {
            // 用户取消或其它 runner 已抢先落终态，结果作废。
        }
    }

    @Override
    public void onHeartbeat(RunJobDispatch.Job job) {
        if (runs.get(job.runId()).map(h -> h.status() == RunStatus.CANCELLED).orElse(false)) {
            diagnoses.cancel(job.runId(), job.accountId(),
                "跨进程取消：Cloud HTTP 已落 CANCELLED");
        }
    }
}
