package com.jujin.agent.scheduler;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.BitSet;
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
        executor.shutdown();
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
        var now = LocalDateTime.now();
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
     * Parse "MM HH * * DDDD" and return millis until the next match.
     * Returns -1 if no future match exists within 7 days (safety bound).
     */
    static long computeDelay(String cron) {
        var parts = cron.trim().split("\\s+");
        if (parts.length != 5) {
            return Long.MIN_VALUE; // 结构非法 — 由 register 响亮拒绝
        }
        try {
            return computeDelayParts(parts);
        } catch (IllegalArgumentException e) {
            return Long.MIN_VALUE; // 数值/范围非法
        }
    }

    private static long computeDelayParts(String[] parts) {
        int minute = parsePart(parts[0], 0, 59);
        int hour   = parsePart(parts[1], 0, 23);
        var dowSet = parseDayOfWeek(parts[4]);

        var now = LocalDateTime.now();
        // Check the next 7 days for a match
        for (int i = 0; i <= 7; i++) {
            var candidate = now.toLocalDate().plusDays(i);
            int dow = candidate.getDayOfWeek().getValue(); // 1=Mon, 7=Sun
            if (!dowSet.get(dow)) continue;

            var time = LocalTime.of(hour, minute);
            var candidateDt = LocalDateTime.of(candidate, time);
            if (candidateDt.isBefore(now)) continue; // already passed today

            return ChronoUnit.MILLIS.between(now, candidateDt);
        }
        return -1; // no match within 7 days
    }

    /** Parse a single int or range (e.g. 5, or from-to). */
    private static int parsePart(String s, int min, int max) {
        int val;
        if (s.contains("-")) {
            var range = s.split("-", 2);
            val = Integer.parseInt(range[0].trim());
        } else {
            val = Integer.parseInt(s.trim());
        }
        // 旧实现钳位（99 变 :59）——错配的 cron 静默跑在错误时间是第三种
        // 坏法；越界直接拒绝，register 会因此启动失败。
        if (val < min || val > max) {
            throw new IllegalArgumentException(
                "cron field out of range " + min + "-" + max + ": " + s);
        }
        return val;
    }

    /** Parse day-of-week: *, 1-5, 1,3,5, 0 or 7=Sunday. Returns BitSet indexed by DayOfWeek.getValue() (1-7). */
    private static BitSet parseDayOfWeek(String s) {
        var set = new BitSet(8);
        if ("*".equals(s.trim())) {
            set.set(1, 8); // all days
            return set;
        }
        for (var part : s.split(",")) {
            part = part.trim();
            if (part.contains("-")) {
                var range = part.split("-", 2);
                int from = normalizeDow(Integer.parseInt(range[0].trim()));
                int to   = normalizeDow(Integer.parseInt(range[1].trim()));
                set.set(Math.min(from, to), Math.max(from, to) + 1);
            } else {
                set.set(normalizeDow(Integer.parseInt(part)));
            }
        }
        return set;
    }

    /** cron dow: 0 and 7 are Sunday → DayOfWeek.getValue() 7. 1-6 pass through (Mon..Sat). */
    private static int normalizeDow(int v) {
        if (v == 0 || v == 7) return 7;
        if (v < 1 || v > 6) throw new IllegalArgumentException("day-of-week out of range 0-7: " + v);
        return v;
    }

    // ── helpers ─────────────────────────────────────────────────

    private static String formatNextRun(String cron, LocalDateTime now) {
        long delay = computeDelay(cron);
        if (delay < 0) return "none"; // 含结构非法哨兵
        return now.plus(delay, ChronoUnit.MILLIS)
            .atZone(ZoneId.systemDefault())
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
