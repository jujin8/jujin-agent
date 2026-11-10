package com.jujin.agent.scheduler;

import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import com.jujin.agent.storage.port.Snapshot;

/**
 * **任务进度登记处** —— 让"数据更新到哪一步了"变成可查询的事实。
 *
 * <h2>为什么需要它</h2>
 * `collect` 是 60~90 分钟的异步任务：手动触发后接口立刻返回 `started`，
 * 之后**完全没有可观察性** —— 用户问"跑完了吗 / 卡在哪一步"，只能去翻日志。
 * 有了进度登记，用户可以直接问 agent，agent 用工具读这里回答。
 *
 * <h2>记录什么（以及刻意不记什么）</h2>
 * <ul>
 *   <li>当前步骤名 + 已完成步数 + 开始时间 —— 足够回答"到哪了、还要多久"</li>
 *   <li><b>不</b>预估剩余时间：每步耗时差两个数量级（预热 5 秒，全市场 60 分钟），
 *       任何"预计还需 X 分钟"都是编的</li>
 * </ul>
 *
 * <p>并发：多个任务可同时运行（virtual thread），按任务 id 分槽；单任务内部串行（有 CAS 门），
 * 所以同槽写入不会竞争。
 */
public final class TaskProgress {

    private TaskProgress() {}

    /** 一次运行的状态。 */
    public record Snapshot(String task, boolean running, String phase, int completedSteps,
                           Instant startedAt, Instant updatedAt, boolean lastOk,
                           long lastDurationMs, String lastError) {

        /** 已运行秒数（未运行时为 0）。 */
        public long elapsedSeconds() {
            return running && startedAt != null
                ? Math.max(0, Duration.between(startedAt, Instant.now()).toSeconds()) : 0;
        }

        /** 人读一行（日志/工具共用）—— **不编造剩余时间**。 */
        public String describe() {
            if (!running) {
                if (lastError != null && !lastError.isBlank()) {
                    return String.format("%s 上次失败：%s（耗时 %.1fs）", task, lastError, lastDurationMs / 1000.0);
                }
                if (lastDurationMs <= 0) return task + " 还没跑过";
                return String.format("%s 上次完成：%s（耗时 %.1fs）",
                    task, lastOk ? "成功" : "失败", lastDurationMs / 1000.0);
            }
            return String.format("%s 正在跑：第 %d 步「%s」已完成，已运行 %d 秒",
                task, completedSteps, phase == null ? "启动中" : phase, elapsedSeconds());
        }

        public Map<String, Object> toMap() {
            var m = new LinkedHashMap<String, Object>();
            m.put("task", task);
            m.put("running", running);
            m.put("phase", phase);
            m.put("completedSteps", completedSteps);
            m.put("elapsedSeconds", elapsedSeconds());
            m.put("startedAt", startedAt == null ? null : startedAt.toString());
            m.put("lastOk", lastOk);
            m.put("lastDurationMs", lastDurationMs);
            m.put("lastError", lastError);
            return m;
        }
    }

    /** 内部可变状态。 */
    private static final class State {
        volatile boolean running;
        volatile String phase;
        volatile int completedSteps;
        volatile Instant startedAt;
        volatile Instant updatedAt = Instant.now();
        volatile boolean lastOk = true;
        volatile long lastDurationMs;
        volatile String lastError;
    }

    private static final Map<String, State> STATES = new ConcurrentHashMap<>();

    private static State state(String task) {
        return STATES.computeIfAbsent(task, k -> new State());
    }

    /** 一次运行开始（任务体内的第一步之前调）。 */
    public static void begin(String task) {
        var s = state(task);
        s.running = true;
        s.phase = null;
        s.completedSteps = 0;
        s.startedAt = Instant.now();
        s.updatedAt = s.startedAt;
    }

    /** 进入某一步（步名前调）。 */
    public static void enter(String task, String step) {
        var s = state(task);
        s.phase = step;
        s.updatedAt = Instant.now();
    }

    /** 某一步结束（无论成败都计数 —— "已过 12 步"比"成功了 11 步"更有用）。 */
    public static void done(String task) {
        var s = state(task);
        s.completedSteps++;
        s.updatedAt = Instant.now();
    }

    /** 一次运行结束。 */
    public static void end(String task, boolean ok, long durationMs, String error) {
        var s = state(task);
        s.running = false;
        s.lastOk = ok;
        s.lastDurationMs = durationMs;
        s.lastError = error;
        s.updatedAt = Instant.now();
    }

    /** 读快照（未知任务返回"没跑过"）。 */
    public static Snapshot snapshot(String task) {
        var s = state(task);
        return new Snapshot(task, s.running, s.phase, s.completedSteps, s.startedAt,
            s.updatedAt, s.lastOk, s.lastDurationMs, s.lastError);
    }

    /** 所有有记录的任务。 */
    public static Map<String, Snapshot> all() {
        var out = new LinkedHashMap<String, Snapshot>();
        STATES.keySet().stream().sorted().forEach(k -> out.put(k, snapshot(k)));
        return out;
    }
}
