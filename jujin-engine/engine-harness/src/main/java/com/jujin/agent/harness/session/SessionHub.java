package com.jujin.agent.harness.session;

import com.jujin.agent.session.SessionStore;
import com.jujin.agent.session.SessionStorePort;
import com.jujin.agent.runtime.event.EventProtocol;
import com.jujin.agent.runtime.event.SessionEventType;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.http.sse.SseEvent;
import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Flow;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 会话事件总线 —— 把事件流推给前端/TUI，并支持**断线重连按 seq 续传**。
 *
 * <p><b>先回放再实时</b>：订阅时先补发 {@code after} 之后的历史事件，再接上直播。
 * 这样"断线重连"和"首次打开"用同一条代码路径 —— 客户端只需要记住自己收到的最大 seq。
 *
 * <p><b>慢消费者不阻塞别人，也不给假数据</b>：每个订阅者有自己的有界缓冲。缓冲满了
 * **不丢中间事件**（丢了客户端会以为一切正常，实际少了步骤），而是发一条
 * {@code resync} 然后**关闭连接** —— 客户端带着自己的 seq 重连即可拿全。
 * 这是"宁可断开，不可悄悄少一条"的取舍。
 *
 * <p><b>为什么用 {@code Flow.Publisher}</b>：framework 的 {@code SseEmitter.from(Publisher)}
 * 已经封装了心跳、分片写、异常关闭。自己手写会重复它踩过的坑。
 */
public final class SessionHub {

    private static final Logger LOG = LoggerFactory.getLogger(SessionHub.class);

    /** 单订阅者缓冲上限。 */
    public static final int BUFFER = 256;

    private final SessionStorePort store;
    /** key = account|session → 订阅者集合。 */
    private final Map<String, Set<Sub>> subscribers = new ConcurrentHashMap<>();

    @Inject
    public SessionHub(SessionStorePort store) {
        this.store = store;
    }

    /**
     * 订阅某会话的事件流。
     *
     * @param after 客户端已收到的最大 seq（0 = 从头）
     */
    public Flow.Publisher<SseEvent> stream(String accountId, String sessionId, long after) {
        return subscriber -> {
            var sub = new Sub(accountId, sessionId, subscriber);
            subscribers.computeIfAbsent(key(accountId, sessionId),
                k -> ConcurrentHashMap.newKeySet()).add(sub);
            try {
                subscriber.onSubscribe(sub);
            } catch (Throwable subscriberFailure) {
                // A subscriber that throws from onSubscribe is already unusable; detach it.
                sub.cancel();
                return;
            }

            // 先回放历史再直播。**不能直接让直播事件和回放抢同一条队列**：
            // 订阅注册在前，回放期间产生的直播事件会先入队，旧历史随后才追上来，
            // 客户端就会先看到新 turnId、再看到旧正文（实测 TUI 把旧回答当成新一轮）。
            // 因此回放期间把直播事件暂存，回放结束后按 seq 合并。
            try {
                var history = store.eventsAfter(accountId, sessionId, after);
                for (var e : history) {
                    if (SessionEventType.isInternal(e.type())) continue;
                    sub.replay(e);
                }
            } catch (Throwable historyFailure) {
                // Flow publishers signal failures to the subscriber; they must not throw from
                // subscribe() after registering a live subscription that would keep emitting.
                sub.cancel();
                try {
                    subscriber.onError(historyFailure);
                } catch (Throwable ignored) {
                    // Subscriber callbacks are outside the publisher's control.
                }
            } finally {
                // Always release replay staging, including the error path.
                sub.finishReplay();
            }
        };
    }

    /** 发布一个事件（记录器写盘后调用）。 */
    public void publish(String accountId, String sessionId, EventProtocol.Envelope envelope) {
        var set = subscribers.get(key(accountId, sessionId));
        if (set == null || set.isEmpty()) return;
        if (SessionEventType.isInternal(envelope.type())) return;
        for (var sub : set) sub.live(envelope);
    }

    /** 当前订阅者数（观测/测试）。 */
    public int subscriberCount(String accountId, String sessionId) {
        var set = subscribers.get(key(accountId, sessionId));
        return set == null ? 0 : set.size();
    }

    private static String key(String accountId, String sessionId) {
        return accountId + "|" + sessionId;
    }

    /** 事件信封 → SSE 帧（`id` 用 seq，天然支持 EventSource 的 Last-Event-ID 续传）。 */
    static SseEvent toSse(EventProtocol.Envelope e) {
        return new SseEvent(JsonUtils.toJson(e.toMap()), String.valueOf(e.seq()), "agent", null);
    }

    /** 让客户端重连（缓冲溢出时用）。 */
    static SseEvent resyncEvent(String reason, long lastSeq) {
        var payload = new java.util.LinkedHashMap<String, Object>();
        payload.put("v", EventProtocol.VERSION);
        payload.put("seq", lastSeq);
        payload.put("type", "resync");
        payload.put("at", System.currentTimeMillis());
        payload.put("data", Map.of("reason", reason, "resumeAfter", lastSeq));
        return new SseEvent(JsonUtils.toJson(payload), String.valueOf(lastSeq), "agent", null);
    }

    /** 单个订阅者 —— 尊重下游需求（request(n)），而不是无脑推送。 */
    private final class Sub implements Flow.Subscription {
        private final String accountId;
        private final String sessionId;
        private final Flow.Subscriber<? super SseEvent> downstream;
        private final java.util.concurrent.BlockingQueue<EventProtocol.Envelope> buffer =
            new java.util.concurrent.LinkedBlockingQueue<>(BUFFER);
        private final AtomicBoolean cancelled = new AtomicBoolean();
        private final AtomicBoolean draining = new AtomicBoolean();
        /** Flow requires serialized downstream signals; overflow can race an in-flight drain. */
        private final Object signalLock = new Object();
        private final java.util.concurrent.atomic.AtomicLong demand =
            new java.util.concurrent.atomic.AtomicLong();
        private volatile long lastSeq;
        /** 回放期间先留住直播事件，回放结束再按 seq 合并；否则旧历史会排到新事件后面。 */
        private final Object replayLock = new Object();
        private boolean replaying = true;
        /** 回放过的 seq。不能用“seq ≤ 最大值”判重：seq 分配和落盘不是原子的，可能先写大号。 */
        private final java.util.Set<Long> replayedSeqs = new java.util.HashSet<>();
        private final ArrayList<EventProtocol.Envelope> pendingLive = new ArrayList<>();

        Sub(String accountId, String sessionId, Flow.Subscriber<? super SseEvent> downstream) {
            this.accountId = accountId;
            this.sessionId = sessionId;
            this.downstream = downstream;
        }

        /** 回放事件：历史本身已按 seq 升序，直接入队。 */
        void replay(EventProtocol.Envelope e) {
            synchronized (replayLock) {
                replayedSeqs.add(e.seq());
            }
            push(e);
        }

        /** 直播事件：回放尚未结束时先暂存，避免插到旧历史前面。 */
        void live(EventProtocol.Envelope e) {
            synchronized (replayLock) {
                if (replaying) {
                    pendingLive.add(e);
                    return;
                }
            }
            push(e);
        }

        /** 回放结束：合并暂存的直播事件；与回放重叠的 seq 跳过。 */
        void finishReplay() {
            synchronized (replayLock) {
                replaying = false;
                pendingLive.sort(java.util.Comparator.comparingLong(EventProtocol.Envelope::seq));
                for (var e : pendingLive) {
                    // 只跳过**确实已经回放过**的同 seq；不能按水位线丢，
                    // 否则 seq 分配/落盘乱序时会静默少一条事件。
                    if (!replayedSeqs.contains(e.seq())) push(e);
                }
                pendingLive.clear();
                replayedSeqs.clear();
            }
        }

        /**
         * 入队（回放事件直接入队；直播事件在回放结束后才走这里）。
         *
         * <p>**尊重 request(n)**：下游没请求就不发。这不是礼节，是必需的 ——
         * `SseEmitter` 会按需请求；如果我们无视需求猛推，事件会堆在它内部，
         * 等于把"有界缓冲"搬到了看不见的地方。
         */
        void push(EventProtocol.Envelope e) {
            if (cancelled.get()) return;
            if (!buffer.offer(e)) {
                onOverflow();
                return;
            }
            drain();
        }

        private void drain() {
            if (!draining.compareAndSet(false, true)) return;
            boolean ownsDrain = true;
            try {
                while (true) {
                    EventProtocol.Envelope e;
                    while (!cancelled.get() && demand.get() > 0 && (e = buffer.poll()) != null) {
                        demand.decrementAndGet();
                        emit(e);
                    }

                    // Release, then re-check. A concurrent request()/push() may have
                    // observed draining=true just before this release and returned.
                    draining.set(false);
                    ownsDrain = false;
                    if (cancelled.get() || demand.get() <= 0 || buffer.isEmpty()) return;
                    if (!draining.compareAndSet(false, true)) return;
                    ownsDrain = true;
                }
            } finally {
                // Do not clear another thread's drain ownership after a successful handoff.
                if (ownsDrain) draining.set(false);
            }
        }

        private void emit(EventProtocol.Envelope e) {
            synchronized (signalLock) {
                if (cancelled.get()) return;
                try {
                    lastSeq = Math.max(lastSeq, e.seq());
                    downstream.onNext(toSse(e));
                } catch (RuntimeException ex) {
                    LOG.debug("下发事件失败，取消订阅: {}", ex.getMessage());
                    cancel();
                }
            }
        }

        /** 缓冲溢出：先原子取消并摘除，再串行发 resync/complete。 */
        private void onOverflow() {
            if (!cancelled.compareAndSet(false, true)) return;
            detach();
            buffer.clear();
            synchronized (signalLock) {
                try {
                    downstream.onNext(resyncEvent("lag", lastSeq));
                } catch (RuntimeException ignored) { }
                try {
                    downstream.onComplete();
                } catch (RuntimeException ignored) { }
            }
        }

        private void detach() {
            subscribers.computeIfPresent(key(accountId, sessionId), (ignored, set) -> {
                set.remove(this);
                return set.isEmpty() ? null : set;
            });
        }

        @Override public void request(long n) {
            if (cancelled.get()) return;
            if (n <= 0) {
                if (!cancelled.compareAndSet(false, true)) return;
                detach();
                buffer.clear();
                synchronized (signalLock) {
                    try {
                        downstream.onError(new IllegalArgumentException(
                            "Flow.Subscription.request(n) requires n > 0"));
                    } catch (RuntimeException ignored) { }
                }
                return;
            }
            // 上限保护：下游狂要也不让内部计数无限增长
            long cap = (long) BUFFER * 4;
            demand.updateAndGet(d -> n >= cap - d ? cap : d + n);
            drain();
        }

        @Override public void cancel() {
            if (!cancelled.compareAndSet(false, true)) return;
            detach();
            buffer.clear();
        }
    }
}
