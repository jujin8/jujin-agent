package com.jujin.agent.scheduler.port;

import java.util.List;
import java.util.Map;

/** 用户定时任务的持久化端口 —— 本地 SQLite / cloud Postgres 都实现同一 CRUD + 认领语义。 */
public interface ScheduleStorePort {

    /** 一条定时任务。 */
    record Schedule(
        String id, String accountId, String name, String prompt, String cron,
        long nextFireAt, boolean paused,
        long createdAt, long lastFiredAt, String lastStatus, String lastError,
        String condition, boolean silentWhenUnchanged, String lastResultHash,
        String lastDataSignature, int failureCount) {}

    /** 一次触发记录。 */
    record Run(String id, String scheduleId, long firedAt, long finishedAt,
               boolean ok, String resultText, String error,
               String status, long heartbeatAt, boolean silent, String skippedReason) {}

    Schedule create(String accountId, String id, String name, String prompt,
                    String cron, long nextFireAt);

    Schedule create(String accountId, String id, String name, String prompt,
                    String cron, long nextFireAt, String condition,
                    boolean silentWhenUnchanged);

    boolean setPaused(String accountId, String id, boolean paused, long nextFireAt);

    boolean delete(String accountId, String id);

    boolean claimDue(String accountId, String id, long expectedNextFireAt);

    boolean claimDue(String accountId, String id, long expectedNextFireAt,
                     String owner, long leaseTtlMs);

    /**
     * 手动运行认领租约：不修改 next_fire_at / paused / failure_count，
     * 只要求当前没有其他运行者持有有效租约。
     */
    boolean claimManual(String accountId, String id, String owner, long leaseTtlMs);

    boolean renewLease(String accountId, String id, String owner, long leaseTtlMs);

    int reclaimExpiredLeases(String accountId, long now);

    void finish(String accountId, String id, long nextFireAt, boolean ok, String error);

    /** Finish only if this worker still owns the schedule lease. */
    default void finish(String accountId, String id, String owner, long nextFireAt,
                        boolean ok, String error) {
        finish(accountId, id, nextFireAt, ok, error);
    }

    /**
     * 手动运行收口：只更新 last_* 并释放租约，不改变 cron 排期/暂停状态/失败计数。
     */
    void finishManual(String accountId, String id, String owner, boolean ok, String error);

    void recordRun(String accountId, Run run);

    void beginRun(String accountId, String runId, String scheduleId, long firedAt);

    void heartbeat(String accountId, String runId);

    void closeRun(String accountId, String runId, String status, boolean ok,
                  String text, String error, boolean silent, String skippedReason);

    List<String> reclaimZombieRuns(String accountId, long staleBefore);

    void setFingerprints(String accountId, String scheduleId,
                         String resultHash, String dataSignature);

    int rescheduleOrphans(String accountId, java.util.function.ToLongFunction<String> nextFromCron);

    List<Schedule> list(String accountId);

    Schedule get(String accountId, String id);

    List<Schedule> due(String accountId, long now);

    List<Run> runs(String accountId, String scheduleId, int limit);

    Map<String, Object> describe(Schedule s);
}
