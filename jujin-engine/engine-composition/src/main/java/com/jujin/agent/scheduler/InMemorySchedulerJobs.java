package com.jujin.agent.scheduler;

import com.jujin.agent.scheduler.port.SchedulerJobPort.Run;
import com.jujin.agent.scheduler.port.SchedulerJobPort;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * local 单进程的任务锁与 run 账本。
 *
 * <p>锁语义与 cloud 的 PostgreSQL 实现一致：同一 job 同时只能有一个 owner；
 * 锁过期后允许接管，并把上一条仍是 {@code RUNNING} 的 run 标成 {@code INTERRUPTED}
 * —— "进程死了"和"任务跑完了"不能都显示成运行中。
 */
public final class InMemorySchedulerJobs implements SchedulerJobPort {

    private static final int MAX_RUNS = 200;

    private record Lock(String owner, String runId, long expiresAt) { }

    private final Map<String, Lock> locks = new HashMap<>();
    private final List<Run> runs = new ArrayList<>();

    @Override
    public synchronized boolean tryStart(String job, String runId, String owner, long ttlMs) {
        long now = System.currentTimeMillis();
        Lock current = locks.get(job);
        if (current != null && current.expiresAt() > now) return false;
        locks.put(job, new Lock(owner, runId, now + Math.max(1, ttlMs)));
        interruptPrevious(job, now);
        runs.add(0, new Run(job, runId, owner, now, null, "RUNNING", null));
        while (runs.size() > MAX_RUNS) runs.remove(runs.size() - 1);
        return true;
    }

    @Override
    public synchronized boolean renew(String job, String owner, long ttlMs) {
        long now = System.currentTimeMillis();
        Lock current = locks.get(job);
        if (current == null || !current.owner().equals(owner) || current.expiresAt() <= now) {
            return false;
        }
        locks.put(job, new Lock(owner, current.runId(), now + Math.max(1, ttlMs)));
        return true;
    }

    @Override
    public synchronized void finish(String job, String runId, String owner, String status,
                                    String error) {
        Lock current = locks.get(job);
        if (current != null && current.owner().equals(owner) && current.runId().equals(runId)) {
            locks.remove(job);
        }
        long now = System.currentTimeMillis();
        for (int i = 0; i < runs.size(); i++) {
            Run run = runs.get(i);
            if (run.job().equals(job) && run.runId().equals(runId) && run.owner().equals(owner)
                    && "RUNNING".equals(run.status())) {
                runs.set(i, new Run(job, runId, owner, run.startedAt(), now, status, error));
                return;
            }
        }
    }

    @Override
    public synchronized Optional<Run> latest(String job) {
        for (Run run : runs) {
            if (run.job().equals(job)) return Optional.of(run);
        }
        return Optional.empty();
    }

    @Override
    public synchronized List<Run> recent(int limit) {
        int n = Math.max(0, limit);
        return List.copyOf(runs.subList(0, Math.min(n, runs.size())));
    }

    private void interruptPrevious(String job, long now) {
        for (int i = 0; i < runs.size(); i++) {
            Run run = runs.get(i);
            if (run.job().equals(job) && "RUNNING".equals(run.status())) {
                runs.set(i, new Run(run.job(), run.runId(), run.owner(), run.startedAt(), now,
                    "INTERRUPTED", "previous run lost its job lock"));
            }
        }
    }
}
