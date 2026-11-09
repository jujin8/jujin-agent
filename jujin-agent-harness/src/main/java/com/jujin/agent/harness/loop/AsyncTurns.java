package com.jujin.agent.harness.loop;

import com.jujin.agent.data.session.SessionStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.concurrent.ArrayBlockingQueue;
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

    /** 提交结果。 */
    public record Accepted(boolean accepted, String reason) {
        public static Accepted ok() {
            return new Accepted(true, null);
        }

        public static Accepted rejected(String why) {
            return new Accepted(false, why);
        }
    }

    private final TurnRunner turns;
    private final ThreadPoolExecutor pool;
    /** 正在跑的会话（防同一会话重复提交把上下文搅乱）。 */
    private final java.util.Set<String> running = ConcurrentHashMap.newKeySet();

    public AsyncTurns(TurnRunner turns) {
        this.turns = turns;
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
        if (sessionId == null || sessionId.isBlank()) {
            return Accepted.rejected("缺少会话 id");
        }
        if (!running.add(sessionId)) {
            return Accepted.rejected("该会话已有任务在跑：" + sessionId);
        }
        try {
            pool.execute(() -> {
                try {
                    var r = turns.run(accountId, sessionId, body, awaitingTools, failureOf);
                    if (!r.ok()) LOG.warn("[async] 会话 {} 这一轮失败: {}", sessionId, r.error());
                } catch (RuntimeException e) {
                    LOG.warn("[async] 会话 {} 提交的任务异常: {}", sessionId, e.getMessage());
                } finally {
                    running.remove(sessionId);
                }
            });
            return Accepted.ok();
        } catch (java.util.concurrent.RejectedExecutionException e) {
            running.remove(sessionId);
            // 说清是"忙"而不是"错了" —— 用户/客户端据此重试
            return Accepted.rejected("当前并发已满（" + MAX_CONCURRENT + " 个任务在跑，"
                + QUEUE + " 个排队），请稍后重试");
        }
    }

    /** 请求中止某会话当前这一轮。 */
    public boolean interrupt(String sessionId) {
        if (sessionId == null) return false;
        turns.cancel(sessionId);
        return true;
    }

    /** 某会话是否在跑。 */
    public boolean isRunning(String sessionId) {
        return running.contains(sessionId);
    }

    /** 正在跑的会话数（观测）。 */
    public int runningCount() {
        return running.size();
    }

    /** 队列积压（观测）。 */
    public int queued() {
        return pool.getQueue().size();
    }

    /** 关闭（测试/停机）。 */
    public void shutdown() {
        pool.shutdownNow();
    }
}
