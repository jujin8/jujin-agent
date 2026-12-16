package com.jujin.agent.harness.loop;

import com.jujin.agent.session.SessionStore;
import com.jujin.agent.runtime.session.SessionKey;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 异步一轮 —— **提交即返回**，进度走事件流。
 *
 * <p><b>为什么必须异步</b>：一次深挖诊断跑 2–5 分钟。同步 HTTP 意味着：
 * 用户什么也看不到（只能等）、代理/CDN 会超时断开、客户端无法表达"我在跑"、
 * 更没法中断。**同步阻塞的接口把"看进度"和"能中断"两件事都堵死了。**
 *
 * <p><b>与事件流的分工</b>：本类只回答"接了吗"（提交即返回）；
 * "跑到哪一步"由 {@code GET /api/sessions/{id}/events} 提供。两者解耦，
 * 所以 Web 与 TUI 用同一套，谁先连上都无所谓（事件流会回放）。
 *
 * <p><b>背压与拒绝</b>：有界队列 + 拒绝策略=**报错而不是排队**。
 * 排队的后果是用户点了没反应、几十秒后才开始 —— 那比"现在忙，请稍后"更糟。
 */
public final class AsyncTurns {

    private static final Logger LOG = LoggerFactory.getLogger(AsyncTurns.class);

    /** 并发执行的轮数上限（诊断/BLOCKING 型任务不该无限并行）。 */
    public static final int MAX_CONCURRENT = 2;

    /** 排队上限 —— 超了直接拒。 */
    public static final int QUEUE = 8;

    /** 运行登记续期间隔（登记 TTL 是 10 分钟）。 */
    static final long RUNNING_HEARTBEAT_MS = 3 * 60 * 1000;

    /**
     * 提交结果。
     *
     * <p>{@code kind} 区分两种拒绝：**该会话已有任务在跑**（可以排队等它跑完）与
     * **池子满了**（排队也没意义，整个服务都在忙）。调用方据此决定"排队"还是"直接拒"。
     * 之前只有一句话，调用方只能拿字符串做匹配 —— 文案一改就静默变错。
     */
    public record Accepted(boolean accepted, String reason, Kind kind) {

        public enum Kind {
            /** 会话已有任务在跑 —— 可排队。 */
            SESSION_BUSY,
            /** 全局并发/队列已满 —— 不可排队。 */
            POOL_FULL,
            /** 参数不合法。 */
            INVALID
        }

        public static Accepted ok() {
            return new Accepted(true, null, null);
        }

        public static Accepted rejected(Kind kind, String why) {
            return new Accepted(false, why, kind);
        }
    }

    private final TurnRunner turns;
    private final ThreadPoolExecutor pool;
    private final AsyncRunningStore running;
    private final AsyncSlotStore slots;
    private final ScheduledExecutorService heartbeat = Executors.newSingleThreadScheduledExecutor(
        Thread.ofPlatform().daemon(true).name("async-running-heartbeat").factory());

    public AsyncTurns(TurnRunner turns) {
        this(turns, new InMemoryAsyncRunningStore(),
            new InMemoryAsyncSlotStore(MAX_CONCURRENT));
    }

    @com.jujin.freeway.ioc.annotation.Inject
    public AsyncTurns(TurnRunner turns, AsyncRunningStore running, AsyncSlotStore slots) {
        this.turns = turns;
        this.running = running == null ? new InMemoryAsyncRunningStore() : running;
        this.slots = slots == null
            ? new InMemoryAsyncSlotStore(MAX_CONCURRENT) : slots;
        this.pool = new ThreadPoolExecutor(MAX_CONCURRENT, MAX_CONCURRENT,
            0L, TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(QUEUE),
            r -> {
                var t = new Thread(r, "turn-async");
                t.setDaemon(true);
                return t;
            },
            // 满了**直接拒**：排队会让用户"点了没反应"，比明确报忙更糟
            new ThreadPoolExecutor.AbortPolicy());
    }

    /**
     * 提交一轮（立即返回）。
     *
     * @param body 一轮的正文
     * @param awaitingTools 返回"被拦成需确认的工具名"，非空即挂起
     */
    public <T> Accepted submit(String accountId, String sessionId,
                               TurnRunner.Body<T> body,
                               java.util.function.Function<T, java.util.List<String>> awaitingTools) {
        return submit(accountId, sessionId, body, awaitingTools, null);
    }

    /**
     * 提交一轮，并携带**业务失败判定**（模型失败/触顶在返回值里，不在异常里）。
     *
     * @param failureOf 从业务返回值取失败原因；null = 只看异常
     */
    public <T> Accepted submit(String accountId, String sessionId,
                               TurnRunner.Body<T> body,
                               java.util.function.Function<T, java.util.List<String>> awaitingTools,
                               java.util.function.Function<T, String> failureOf) {
        return submit(accountId, sessionId, body, awaitingTools, failureOf, null);
    }

    /**
     * 提交一轮，并在**这一轮结束（闸已释放）之后**执行 {@code afterTurn}。
     *
     * <p>为什么需要这个钩子：如果想"跑完接着跑队列"，drain 只能放在 {@code turns.run}
     * 返回之后 —— 放在 body 里面时，本轮还占着会话闸，续跑的那一轮会被自己的闸拒掉。
     *
     * <p>{@code afterTurn} 在本轮仍算"会话忙"时执行（{@code running} 还没移除），
     * 所以期间新提交的消息仍然排队，不会插到队列前面。
     */
    public <T> Accepted submit(String accountId, String sessionId,
                               TurnRunner.Body<T> body,
                               java.util.function.Function<T, java.util.List<String>> awaitingTools,
                               java.util.function.Function<T, String> failureOf,
                               Runnable afterTurn) {
        return submit(accountId, sessionId, body, awaitingTools, failureOf, afterTurn, null);
    }

    /**
     * 提交一轮，并在 {@code afterTurn} 之后、运行登记与并发槽释放完成后执行 {@code afterCleanup}。
     *
     * <p>为什么需要这个钩子：drain 取空队列到 running 登记移除之间存在窗口；
     * 期间到达的新消息会看到会话忙而进入队列，但 drain 已经退出。此时由 afterCleanup
     * 在登记释放后复查队列并重新拉起 drain，避免消息永久滞留。仅在任务真正执行后调用
     * （拒绝提交/未执行即被 shutdown 排空的任务不触发）。
     */
    public <T> Accepted submit(String accountId, String sessionId,
                               TurnRunner.Body<T> body,
                               java.util.function.Function<T, java.util.List<String>> awaitingTools,
                               java.util.function.Function<T, String> failureOf,
                               Runnable afterTurn, Runnable afterCleanup) {
        if (accountId == null || accountId.isBlank() || sessionId == null || sessionId.isBlank()) {
            return Accepted.rejected(Accepted.Kind.INVALID, "缺少账户或会话 id");
        }
        var key = SessionKey.of(accountId, sessionId);
        if (!running.add(key)) {
            return Accepted.rejected(Accepted.Kind.SESSION_BUSY,
                "该会话已有任务在跑：" + sessionId);
        }
        String owner = "async-" + java.util.UUID.randomUUID();
        int slot;
        try {
            slot = slots.tryAcquire(owner, RUNNING_HEARTBEAT_MS * 4);
        } catch (RuntimeException e) {
            running.remove(key);
            throw e;
        }
        if (slot < 0) {
            running.remove(key);
            return Accepted.rejected(Accepted.Kind.POOL_FULL,
                "当前并发已满（全副本上限 " + MAX_CONCURRENT + "）");
        }
        ScheduledFuture<?> beat;
        try {
            beat = heartbeat.scheduleAtFixedRate(() -> {
                // 周期任务抛异常会被 ScheduledExecutorService 永久取消后续执行：
                // 单次续期/DB 抖动必须吞在本 tick 内，下一次继续续租。
                try {
                    if (!running.touch(key)) {
                        LOG.warn("[async] 会话 {} 运行登记续期失败（可能已过期）", sessionId);
                    }
                    if (!slots.touch(slot, owner, RUNNING_HEARTBEAT_MS * 4)) {
                        LOG.warn("[async] 并发槽 {} 续期失败", slot);
                    }
                } catch (RuntimeException e) {
                    LOG.warn("[async] 会话 {} 心跳续期异常: {}", sessionId, e.getMessage());
                }
            }, RUNNING_HEARTBEAT_MS, RUNNING_HEARTBEAT_MS, TimeUnit.MILLISECONDS);
        } catch (RuntimeException e) {
            try { slots.release(slot, owner); }
            catch (RuntimeException releaseErr) {
                LOG.warn("[async] 心跳调度失败后释放并发槽 {} 失败: {}", slot, releaseErr.getMessage());
            }
            running.remove(key);
            LOG.warn("[async] 会话 {} 心跳调度失败: {}", sessionId, e.getMessage());
            return Accepted.rejected(Accepted.Kind.POOL_FULL, "异步任务调度暂不可用，请稍后重试");
        }
        var cleaned = new java.util.concurrent.atomic.AtomicBoolean(false);
        Runnable cleanup = () -> {
            if (!cleaned.compareAndSet(false, true)) return;
            beat.cancel(false);
            try {
                slots.release(slot, owner);
            } catch (RuntimeException e) {
                LOG.warn("[async] 释放并发槽 {} 失败: {}", slot, e.getMessage());
            } finally {
                running.remove(key);
            }
        };
        var task = new TrackedTask(() -> {
            try {
                var r = turns.run(accountId, sessionId, body, awaitingTools, failureOf);
                // 同步入口可能在登记之后抢到租约：此时 BUSY 拒绝没有执行 body（消息未丢副作用），
                // 等闸释放后重试，不能把已经 202 受理的消息静默丢掉。
                while (r.busy() && !Thread.currentThread().isInterrupted()) {
                    try {
                        Thread.sleep(50);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                    r = turns.run(accountId, sessionId, body, awaitingTools, failureOf);
                }
                if (!r.ok()) LOG.warn("[async] 会话 {} 这一轮失败: {}", sessionId, r.error());
                if (afterTurn != null) afterTurn.run();
            } catch (RuntimeException e) {
                LOG.warn("[async] 会话 {} 提交的任务异常: {}", sessionId, e.getMessage());
            }
        }, cleanup, afterCleanup);
        try {
            pool.execute(task);
            return Accepted.ok();
        } catch (java.util.concurrent.RejectedExecutionException e) {
            task.cleanupNow();
            // 说清是"忙"而不是"错了" —— 用户/客户端据此重试
            return Accepted.rejected(Accepted.Kind.POOL_FULL,
                "当前并发已满（" + MAX_CONCURRENT + " 个任务在跑，"
                + QUEUE + " 个排队），请稍后重试");
        } catch (RuntimeException e) {
            task.cleanupNow();
            throw e;
        }
    }

    /** 带幂等清理的任务包装：正常跑完、拒绝执行或 shutdownNow 排空队列都会释放登记/槽位。 */
    private static final class TrackedTask implements Runnable {
        private final Runnable body;
        private final Runnable cleanup;
        private final Runnable afterCleanup;
        private final java.util.concurrent.atomic.AtomicBoolean cleaned =
            new java.util.concurrent.atomic.AtomicBoolean(false);

        TrackedTask(Runnable body, Runnable cleanup) {
            this(body, cleanup, null);
        }

        TrackedTask(Runnable body, Runnable cleanup, Runnable afterCleanup) {
            this.body = body;
            this.cleanup = cleanup;
            this.afterCleanup = afterCleanup;
        }

        @Override public void run() {
            try {
                body.run();
            } finally {
                cleanupNow();
                if (afterCleanup != null) {
                    try {
                        afterCleanup.run();
                    } catch (RuntimeException e) {
                        LOG.warn("[async] 任务收尾回调失败: {}", e.getMessage());
                    }
                }
            }
        }

        void cleanupNow() {
            if (!cleaned.compareAndSet(false, true)) return;
            try {
                cleanup.run();
            } catch (RuntimeException e) {
                LOG.warn("[async] 任务清理失败: {}", e.getMessage());
            }
        }
    }

    /** 请求中止某账户会话当前这一轮。 */
    public boolean interrupt(String accountId, String sessionId) {
        if (accountId == null || sessionId == null) return false;
        turns.cancel(accountId, sessionId);
        return true;
    }

    /** 某账户会话是否在跑。 */
    public boolean isRunning(String accountId, String sessionId) {
        return accountId != null && sessionId != null
            && running.contains(SessionKey.of(accountId, sessionId));
    }

    /** 正在跑的会话数（观测）。 */
    public int runningCount() {
        return running.count();
    }

    /** 队列积压（观测）。 */
    public int queued() {
        return pool.getQueue().size();
    }

    /** 关闭（测试/停机）：排空未执行队列并释放其 running/slot 登记。 */
    public void shutdown() {
        for (Runnable queued : pool.shutdownNow()) {
            if (queued instanceof TrackedTask task) task.cleanupNow();
        }
        heartbeat.shutdownNow();
    }
}
