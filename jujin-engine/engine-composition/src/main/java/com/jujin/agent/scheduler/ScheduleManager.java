package com.jujin.agent.scheduler;

import com.jujin.agent.storage.MarketTime;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Central scheduler for periodic agent tasks (data collection, batch scoring,
 * reflection, backtest, cleanup). Replaces scattered per-module schedulers.
 *
 * <p>Tasks are registered with cron-style expressions and run on virtual threads.
 * Failed tasks are logged and re-scheduled — a single task failure never
 * crashes the scheduler or affects other tasks.
 *
 * <p>Cron format: {@code minute hour * * dayOfWeek}
 * <pre>
 *   minute     0-59
 *   hour       0-23
 *   dayOfWeek  1=Mon, 7=Sun; ranges: 1-5 (weekdays), comma: 1,3,5;
 *              0 and 7 both mean Sunday (cron convention)
 * </pre>
 *
 * <h3>Default schedule</h3>
 * <pre>
 *   30 15 * * 1-5    collect    Mon-Fri 15:30  K-line + sector collection
 *   0  17 * * 1-5    batch      Mon-Fri 17:00  quantitative scoring + recommendations
 *   0  6  * * 1-5    reflect    Mon-Fri 06:00  resolve pending memory entries
 *   0  3  * * *      cleanup    Daily 03:00    purge old checkpoints + stale data
 * </pre>
 */
public final class ScheduleManager {

    private static final Logger LOG = LoggerFactory.getLogger("com.jujin.agent.scheduler");

    private final ScheduledExecutorService executor;
    private final List<ScheduledTask> tasks;
    private volatile boolean running;
    /** leader 租约丢失后暂停新触发；执行器与已注册任务保留，接管回来可直接恢复。 */
    private volatile boolean acceptingNew = true;

    public ScheduleManager() {
        this.executor = Executors.newSingleThreadScheduledExecutor(
            Thread.ofPlatform().daemon(true).name("agent-scheduler").factory());
        this.tasks = new ArrayList<>();
    }

    /** Register a task. Safe before {@link #start()}. */
    public ScheduleManager register(String id, String cron, Runnable action) {
        // 注册即解析 — 非法 cron 当场抛，不等首个触发/静默跳过（AGENTS.md：
        // 无效配置要让启动失败，不要悄悄漏跑）。
        if (computeDelay(cron) == Long.MIN_VALUE) {
            throw new IllegalArgumentException(
                "Task '" + id + "' has unparseable cron expression: '" + cron
                    + "' (expected 'minute hour * * dayOfWeek', dow 0/7=Sunday)");
        }
        tasks.add(new ScheduledTask(id, cron, action));
        return this;
    }

    /** Start all registered tasks. Idempotent. */
    public void start() {
        if (running) return;
        running = true;
        LOG.info("ScheduleManager starting with {} task(s)", tasks.size());
        for (var task : tasks) {
            scheduleNext(task);
        }
    }

    /** Stop all tasks. Safe to call multiple times. */
    public void stop() {
        running = false;
        // 排期线程只放未来延迟任务；shutdown() 默认仍会等这些延迟任务到期，
        // 导致 stop 无意义地卡满 5s。shutdownNow() 立即取消尚未到期的排期，
        // 已派发到虚拟线程的任务不受影响（与 pauseTriggers 语义一致）。
        executor.shutdownNow();
        try {
            if (!executor.awaitTermination(5, TimeUnit.SECONDS)) {
                executor.shutdownNow();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            executor.shutdownNow();
        }
        LOG.info("ScheduleManager stopped");
    }

    public boolean isRunning() { return running; }

    /** 暂停新的 cron/manual 触发；已经在跑的任务不打断。 */
    public void pauseTriggers() { acceptingNew = false; }

    /** 恢复触发；与 {@link #pauseTriggers()} 成对，重复调用幂等。 */
    public void resumeTriggers() { acceptingNew = true; }

    public boolean acceptingTriggers() { return acceptingNew; }

    /**
     * Fire a registered task now (non-blocking): the body runs on a virtual
     * thread exactly like cron-triggered runs — a manual collect no longer
     * pins the HTTP request thread for hours. Returns "started"; "skipped"
     * when the task is already running (the CAS overlap guard is the gate).
     */
    public Map<String, Object> runNow(String id) {
        var task = tasks.stream().filter(t -> t.id.equals(id)).findFirst().orElse(null);
        if (task == null) {
            return Map.of("error", "unknown task '" + id + "'");
        }
        if (!acceptingNew) {
            return Map.of("status", "skipped", "reason", "scheduler is standby");
        }
        if (!task.running.compareAndSet(false, true)) {
            return Map.of("status", "skipped", "reason", "task '" + id + "' already running");
        }
        task.lastRan = Instant.now();
        task.lastOk = true;
        long start = System.currentTimeMillis();
        String runId = task.id + "-" + start;
        TaskProgress.begin(task.id);
        Thread.ofVirtual().name("sched-now-" + task.id).start(() -> {
            try {
                LOG.info("[{}] manual run starting", task.id);
                task.action.run();
                task.lastDurationMs = System.currentTimeMillis() - start;
                // 成功路径也必须收口 TaskProgress：旧实现只在异常分支 end，
                // 手动任务跑完后 /status 会永久显示 running=true。
                TaskProgress.end(task.id, true, task.lastDurationMs, null);
                LOG.info("[{}] manual run completed in {}ms", task.id, task.lastDurationMs);
            } catch (Exception e) {
                task.lastOk = false;
                task.lastDurationMs = System.currentTimeMillis() - start;
                TaskProgress.end(task.id, false, task.lastDurationMs, String.valueOf(e.getMessage()));
                LOG.error("[{}] manual run failed after {}ms: {}", task.id,
                    task.lastDurationMs, String.valueOf(e.getMessage()));
            } finally {
                task.running.set(false);
            }
        });
        return Map.of("status", "started", "runId", runId,
            "note", "异步执行；用 GET /api/scheduler/" + task.id + "/status 查进度");
    }

    /** Return observable status for all registered tasks. */
    public List<Map<String, Object>> status() {
        var list = new ArrayList<Map<String, Object>>();
        var now = LocalDateTime.now(MarketTime.CN_ZONE);
        for (var t : tasks) {
            var m = new LinkedHashMap<String, Object>();
            m.put("id", t.id);
            m.put("cron", t.cron);
            m.put("nextRun", formatNextRun(t.cron, now));
            if (t.lastRan != null) {
                m.put("lastRan", t.lastRan.toString());
                m.put("lastDurationMs", t.lastDurationMs);
                m.put("lastOk", t.lastOk);
            }
            list.add(m);
        }
        return list;
    }

    // ── scheduling ─────────────────────────────────────────────────

    private void scheduleNext(ScheduledTask task) {
        if (!running) return;
        long delay = computeDelay(task.cron);
        if (delay < 0) {
            LOG.warn("[{}] no future match for cron '{}' within 7d — task skipped",
                task.id, task.cron);
            return;
        }
        executor.schedule(() -> runTask(task), delay, TimeUnit.MILLISECONDS);
    }

    private void runTask(ScheduledTask task) {
        if (!running) return;
        if (!acceptingNew) {
            // 保持排期节奏：接管回来后下一拍照常触发，不需要重建 ScheduleManager。
            scheduleNext(task);
            return;
        }
        if (!task.running.compareAndSet(false, true)) {
            LOG.debug("[{}] cron trigger skipped — already running", task.id);
            scheduleNext(task);
            return;
        }
        // 排期线程只负责认领+派生：任务体跑在独立虚拟线程，长任务（如全市场
        // 采集数小时）不再头阻塞后续 17:00 批次；running CAS 是唯一重叠闸。
        long start = System.currentTimeMillis();
        task.lastRan = Instant.now();
        task.lastOk = true;
        Thread.ofVirtual().name("sched-" + task.id).start(() -> {
            try {
                LOG.info("[{}] starting", task.id);
                task.action.run();
                task.lastDurationMs = System.currentTimeMillis() - start;
                LOG.info("[{}] completed in {}ms", task.id, task.lastDurationMs);
            } catch (Exception e) {
                task.lastOk = false;
                task.lastDurationMs = System.currentTimeMillis() - start;
                LOG.error("[{}] failed after {}ms: {}", task.id,
                    task.lastDurationMs, String.valueOf(e.getMessage()));
            } finally {
                task.running.set(false);
            }
        });
        scheduleNext(task);
    }

    // ── cron parser ────────────────────────────────────────────────

    /**
     * cron → 距下一次触发的毫秒数（{@code Long.MIN_VALUE} = 表达式非法，register 会响亮拒绝）。
     *
     * <p>**委托** {@link com.jujin.agent.storage.cron.CronDelay}：用户定时任务（本类之外还有
     * ScheduleStore 那条链）与基础设施调度必须用同一套 cron 语义，否则同一个表达式
     * 在两边会算出不同的下次触发时间 —— 那是这类系统里最难查的一类 bug。
     * 本类曾经自带一份完整解析（分/时/星期 + 钳位），已经和 CronDelay 分叉过（哨兵值都不同）。
     */
    static long computeDelay(String cron) {
        long ms = com.jujin.agent.storage.cron.CronDelay.msUntilNext(
            cron, java.time.Instant.ofEpochMilli(System.currentTimeMillis()), MarketTime.CN_ZONE);
        return ms < 0 ? Long.MIN_VALUE : ms;
    }

    // ── helpers ─────────────────────────────────────────────────

    private static String formatNextRun(String cron, LocalDateTime now) {
        long delay = computeDelay(cron);
        if (delay < 0) return "none"; // 含结构非法哨兵
        return now.plus(delay, ChronoUnit.MILLIS)
            .atZone(MarketTime.CN_ZONE)
            .toInstant().toString();
    }

    // ── data model ─────────────────────────────────────────────────

    private static final class ScheduledTask {
        final String id;
        final String cron;
        final Runnable action;
        final AtomicBoolean running = new AtomicBoolean(false);
        volatile Instant lastRan;
        volatile long lastDurationMs;
        volatile boolean lastOk;

        ScheduledTask(String id, String cron, Runnable action) {
            this.id = id; this.cron = cron; this.action = action;
        }
    }
}
