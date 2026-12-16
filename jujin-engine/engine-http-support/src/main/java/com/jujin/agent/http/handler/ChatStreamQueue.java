package com.jujin.agent.http.handler;

import com.jujin.freeway.http.sse.SseEvent;

import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Flow;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 单请求 SSE 的有界语义队列 —— 把执行线程产生的事件交给
 * {@link com.jujin.freeway.http.sse.SseEmitter#pipe(Flow.Publisher)}。
 *
 * <p>为什么不用 {@code SessionHub}：V1 不提供断线重放，订阅会话流会把“历史回放、
 * 跨副本广播、缓冲溢出 resync”一起带进来。这里只要把**本轮**事件按需交给
 * 当前 HTTP 响应；写盘仍由 SessionRecorder 完成。
 *
 * <p>取消由下游触发：SseEmitter 发现客户端断开时会取消订阅，队列把
 * {@code onCancel} 转成 TurnRunner.cancel。没有单独的 cancel 端点。
 */
final class ChatStreamQueue implements Flow.Publisher<SseEvent> {

    /** 下游不消费时的缓冲上限；超过就显式失败，不能无限吃内存。 */
    private static final int MAX_BUFFERED = 1024;

    private final ConcurrentLinkedQueue<SseEvent> queue = new ConcurrentLinkedQueue<>();
    private final Runnable onCancel;
    private final AtomicBoolean cancelNotified = new AtomicBoolean();
    private final java.util.concurrent.CountDownLatch subscribed =
        new java.util.concurrent.CountDownLatch(1);
    private final Object lock = new Object();

    private Flow.Subscriber<? super SseEvent> subscriber;
    private long demand;
    private boolean completed;
    private boolean terminated;
    private boolean cancelled;
    private boolean draining;
    private Throwable failure;

    ChatStreamQueue(Runnable onCancel) {
        this.onCancel = onCancel == null ? () -> { } : onCancel;
    }

    /** 是否已经因为客户端断开/队列取消而中止。 */
    boolean isCancelled() {
        synchronized (lock) {
            return cancelled;
        }
    }

    /**
     * 等 SSE 真正订阅上再开始跑 turn。返回 false 表示超时/已取消。
     *
     * <p>`ChatStreamHandlers` 先起执行线程、再 `ctx.sse()`；如果连接在订阅前就失败，
     * 旧逻辑仍会把整轮跑完并把事件堆在无人消费的队列里。
     */
    boolean awaitSubscriber(long timeoutMs) throws InterruptedException {
        return subscribed.await(Math.max(1, timeoutMs), java.util.concurrent.TimeUnit.MILLISECONDS)
            && !isCancelled();
    }

    /** 执行线程入队；不阻塞，也不改变 TurnRunner 的写盘顺序。 */
    void offer(SseEvent event) {
        if (event == null) return;
        synchronized (lock) {
            if (completed || terminated || cancelled) return;
            if (queue.size() >= MAX_BUFFERED) {
                // 下游不消费（慢客户端/连接已死）：保留前 1024 条，显式报错并停止增长。
                failure = new IllegalStateException(
                    "SSE 事件消费过慢，缓冲超过 " + MAX_BUFFERED + " 条");
                completed = true;
                drainLocked();
                return;
            }
            queue.add(event);
            drainLocked();
        }
    }

    /** 本轮正常结束：已入队的事件发完后 onComplete。 */
    void complete() {
        synchronized (lock) {
            if (completed || terminated || cancelled) return;
            completed = true;
            drainLocked();
        }
    }

    /** 执行异常：已入队的事件发完后 onError。 */
    void fail(Throwable error) {
        synchronized (lock) {
            if (completed || terminated || cancelled) return;
            failure = error == null ? new IllegalStateException("chat stream failed") : error;
            completed = true;
            drainLocked();
        }
    }

    @Override
    public void subscribe(Flow.Subscriber<? super SseEvent> next) {
        if (next == null) throw new NullPointerException("subscriber");
        synchronized (lock) {
            if (subscriber != null) {
                throw new IllegalStateException("chat stream 只允许一个订阅者");
            }
            subscriber = next;
            subscribed.countDown();
            next.onSubscribe(new Flow.Subscription() {
                @Override
                public void request(long n) {
                    if (n <= 0) return;
                    synchronized (lock) {
                        if (cancelled || terminated) return;
                        demand = Math.min(Long.MAX_VALUE, demand + n);
                        drainLocked();
                    }
                }

                @Override
                public void cancel() {
                    cancelOnce();
                }
            });
            drainLocked();
        }
    }

    private void cancelOnce() {
        boolean notify;
        synchronized (lock) {
            if (cancelled) return;
            // SseEmitter.pipe 在正常完成（onComplete）之后也会调用 subscription.cancel()；
            // 那不是客户端断开，不能去 cancel 当前轮次（否则下一次 turn 可能被误杀）。
            boolean normalCompletion = terminated && failure == null;
            cancelled = true;
            queue.clear();
            subscribed.countDown();   // 唤醒等待订阅的执行线程
            notify = !normalCompletion && cancelNotified.compareAndSet(false, true);
        }
        if (notify) onCancel.run();
    }

    private void drainLocked() {
        if (draining || subscriber == null) return;
        draining = true;
        try {
            while (demand > 0) {
                if (failure != null) {
                    terminated = true;
                    subscriber.onError(failure);
                    return;
                }
                SseEvent event = queue.poll();
                if (event == null) {
                    if (completed) {
                        terminated = true;
                        subscriber.onComplete();
                    }
                    return;
                }
                demand--;
                subscriber.onNext(event);
            }
        } catch (RuntimeException e) {
            terminated = true;
            try {
                subscriber.onError(e);
            } catch (RuntimeException ignored) {
                // 下游已经断了；取消由 SseEmitter 的订阅生命周期负责
            }
        } finally {
            draining = false;
        }
    }
}
