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
            subscriber.onSubscribe(sub);

            // 先回放历史再直播 —— 同一条缓冲，天然保序。
            // 订阅者通常在 onSubscribe 里就 request 了，所以回放会立刻下发。
            for (var e : store.eventsAfter(accountId, sessionId, after)) {
                if (SessionEventType.isInternal(e.type())) continue;
                sub.push(e);
            }
        };
    }

    /** 发布一个事件（记录器写盘后调用）。 */
    public void publish(String accountId, String sessionId, EventProtocol.Envelope envelope) {
        var set = subscribers.get(key(accountId, sessionId));
        if (set == null || set.isEmpty()) return;
        if (SessionEventType.isInternal(envelope.type())) return;
        for (var sub : set) sub.push(envelope);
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
        private final java.util.concurrent.atomic.AtomicLong demand =
            new java.util.concurrent.atomic.AtomicLong();
        private volatile long lastSeq;

        Sub(String accountId, String sessionId, Flow.Subscriber<? super SseEvent> downstream) {
            this.accountId = accountId;
            this.sessionId = sessionId;
            this.downstream = downstream;
        }

        /**
         * 入队（回放与直播同一条缓冲，天然保序）。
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
            try {
                EventProtocol.Envelope e;
                while (!cancelled.get() && demand.get() > 0 && (e = buffer.poll()) != null) {
                    demand.decrementAndGet();
                    emit(e);
                }
            } finally {
                draining.set(false);
            }
        }

        private void emit(EventProtocol.Envelope e) {
            try {
                lastSeq = Math.max(lastSeq, e.seq());
                downstream.onNext(toSse(e));
            } catch (RuntimeException ex) {
                LOG.debug("下发事件失败，取消订阅: {}", ex.getMessage());
                cancel();
            }
        }

        /** 缓冲溢出：发 resync 然后关闭 —— 不让客户端以为"一切正常"。 */
        private void onOverflow() {
            try {
                downstream.onNext(resyncEvent("lag", lastSeq));
            } catch (RuntimeException ignored) { }
            cancel();
            try {
                downstream.onComplete();
            } catch (RuntimeException ignored) { }
        }

        @Override public void request(long n) {
            if (n <= 0 || cancelled.get()) return;
            // 上限保护：下游狂要也不让内部计数无限增长
            demand.updateAndGet(d -> Math.min(d + n, (long) BUFFER * 4));
            drain();
        }

        @Override public void cancel() {
            if (!cancelled.compareAndSet(false, true)) return;
            var set = subscribers.get(key(accountId, sessionId));
            if (set != null) set.remove(this);
            buffer.clear();
        }
    }
}
