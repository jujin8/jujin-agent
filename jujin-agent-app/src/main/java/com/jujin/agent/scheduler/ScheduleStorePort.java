package com.jujin.agent.scheduler;

import java.util.List;
import java.util.Map;

/** 用户定时任务的持久化端口 —— 本地 SQLite / cloud Postgres 都实现同一 CRUD + 认领语义。 */
public interface ScheduleStorePort {

    ScheduleStore.Schedule create(String accountId, String id, String name, String prompt,
                                  String cron, long nextFireAt);

    ScheduleStore.Schedule create(String accountId, String id, String name, String prompt,
                                  String cron, long nextFireAt, String condition,
                                  boolean silentWhenUnchanged);

    boolean setPaused(String accountId, String id, boolean paused, long nextFireAt);

    boolean delete(String accountId, String id);

    boolean claimDue(String accountId, String id, long expectedNextFireAt);

    boolean claimDue(String accountId, String id, long expectedNextFireAt,
                     String owner, long leaseTtlMs);

    boolean renewLease(String accountId, String id, String owner, long leaseTtlMs);

    int reclaimExpiredLeases(String accountId, long now);

    void finish(String accountId, String id, long nextFireAt, boolean ok, String error);

    void recordRun(String accountId, ScheduleStore.Run run);

    void beginRun(String accountId, String runId, String scheduleId, long firedAt);

    void heartbeat(String accountId, String runId);

    void closeRun(String accountId, String runId, String status, boolean ok,
                  String text, String error, boolean silent, String skippedReason);

    List<String> reclaimZombieRuns(String accountId, long staleBefore);

    void setFingerprints(String accountId, String scheduleId,
                         String resultHash, String dataSignature);

    int rescheduleOrphans(String accountId, java.util.function.ToLongFunction<String> nextFromCron);

    List<ScheduleStore.Schedule> list(String accountId);

    ScheduleStore.Schedule get(String accountId, String id);

    List<ScheduleStore.Schedule> due(String accountId, long now);

    List<ScheduleStore.Run> runs(String accountId, String scheduleId, int limit);

    Map<String, Object> describe(ScheduleStore.Schedule s);
}
