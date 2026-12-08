package com.jujin.agent.http.dto;

import java.util.List;
import java.util.Map;

/**
 * 调度端点的响应 DTO —— 系统任务状态 + 用户定时任务。
 *
 * <p>两类东西共用本文件，但**必须分得清**：
 * <ul>
 *   <li>{@code /api/scheduler*}：系统内置任务（采集、预热），只有"运行/状态"两个问题；</li>
 *   <li>{@code /api/schedules*}：用户用对话创建的定时任务，有创建/暂停/恢复/取消与运行历史。</li>
 * </ul>
 * 合成一个 DTO 会让"这是谁的调度"在字段层面消失。
 *
 * <p>可空口径：`lastRan`/`lastDurationMs`/`lastOk` 只在任务跑过之后才有；
 * `nextFireAt`/`lastFiredAt` 为 null 表示"未排期/从未触发"。
 */
public final class ScheduleViews {

    private ScheduleViews() {}

    // ── 系统调度 ────────────────────────────────────────────

    public record Status(boolean running, String mode, boolean leader, String owner,
                         String leaseExpiresAt, boolean accepting, List<RecentRun> recentRuns,
                         String runsError, List<TaskInfo> tasks) {}

    /** 协调器最近的作业运行（跨副本共享时才有）。 */
    public record RecentRun(String job, String runId, String owner, String startedAt,
                            String finishedAt, String status, String error) {}

    /** 一个系统任务的排期状态。 */
    public record TaskInfo(String id, String cron, String nextRun,
                           String lastRan, Long lastDurationMs, Boolean lastOk) {}

    /** 手动触发系统任务：三种结局 —— 已启动 / 跳过（带原因）/ 未知任务。 */
    public record RunNow(String status, String runId, String note, String reason, String error) {}

    /** 单个任务的进度快照。 */
    public record Progress(String task, boolean running, String phase, int completedSteps,
                           long elapsedSeconds, String startedAt, boolean lastOk,
                           long lastDurationMs, String lastError, String describe) {}

    /** 全部任务的进度（按任务 id 索引）。 */
    public record AllProgress(Map<String, Progress> tasks) {}

    // ── 用户定时任务 ────────────────────────────────────────

    public record ListResult(List<Item> schedules) {}

    /** 一条用户定时任务。*/
    public record Item(String id, String name, String cron, boolean paused, String prompt,
                       String nextFireAt, String lastFiredAt, String lastStatus,
                       String lastError, int failureCount, boolean autoDisabled) {}

    public record Created(String result) {}

    public record Paused(boolean paused) {}

    public record Resumed(boolean resumed) {}

    public record Cancelled(boolean cancelled) {}

    /** 手动运行提交结果；`started=false` 时 message 说明为什么没跑。 */
    public record Started(String scheduleId, boolean started, String runId, String message) {}

    /** 运行历史。 */
    public record Runs(String scheduleId, List<RunItem> runs) {}

    public record RunItem(String id, boolean ok, String firedAt, String result, String error) {}
}
