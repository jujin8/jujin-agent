package com.jujin.agent.harness.session;

import com.jujin.agent.session.InMemorySessionRepository;
import com.jujin.agent.session.SessionRecorder;
import com.jujin.agent.session.SessionStore;
import com.jujin.agent.runtime.core.AgentEvent;
import com.jujin.agent.runtime.event.EventProtocol;
import com.jujin.freeway.http.sse.SseEvent;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Flow;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 事件总线 —— **先回放再实时**、断线按 seq 续传、慢消费者宁可断开也不悄悄少事件。
 */
class SessionHubTest {

    private static final String ACC = "local";
    private static final String SID = "s1";

    /** 收集事件的测试订阅者。 */
    private static class Collector implements Flow.Subscriber<SseEvent> {
        final List<String> data = new ArrayList<>();
        final AtomicReference<Throwable> error = new AtomicReference<>();
        final AtomicInteger completed = new AtomicInteger();
        Flow.Subscription subscription;

        @Override public void onSubscribe(Flow.Subscription s) {
            this.subscription = s;
            s.request(Long.MAX_VALUE);
        }

        @Override public void onNext(SseEvent item) {
            synchronized (data) { data.add(item.data()); }
        }

        @Override public void onError(Throwable t) { error.set(t); }

        @Override public void onComplete() { completed.incrementAndGet(); }

        List<String> snapshot() {
            synchronized (data) { return List.copyOf(data); }
        }
    }

    private static EventProtocol.Envelope env(long seq, String type) {
        return new EventProtocol.Envelope(EventProtocol.VERSION, seq, type,
            1_700_000_000_000L + seq, java.util.Map.of("turn", 1));
    }

    @Test
    void nonPositiveDemandSignalsOnErrorAndDetachesSubscriber(@TempDir Path dir) {
        var store = new SessionStore(new InMemorySessionRepository());
        var hub = new SessionHub(store);
        var c = new Collector() {
            @Override public void onSubscribe(Flow.Subscription subscription) {
                this.subscription = subscription;
                subscription.request(0);
            }
        };

        assertDoesNotThrow(() -> hub.stream(ACC, SID, 0).subscribe(c));
        assertInstanceOf(IllegalArgumentException.class, c.error.get());
        assertEquals(0, hub.subscriberCount(ACC, SID));
    }

    @Test
    void repeatedRequestsCannotOverflowDemandCounter(@TempDir Path dir) {
        var store = new SessionStore(new InMemorySessionRepository());
        var hub = new SessionHub(store);
        store.append(ACC, SID, env(1, "turn_started"));

        var c = new Collector() {
            @Override public void onSubscribe(Flow.Subscription s) {
                this.subscription = s;
                s.request(1);
                // 1 + Long.MAX_VALUE overflows a signed long in the old cap expression.
                s.request(Long.MAX_VALUE);
            }
        };
        hub.stream(ACC, SID, 0).subscribe(c);

        assertEquals(1, c.snapshot().size(),
            "合法的多次 request() 不应让 demand 变成负数并卡住事件投递");
        assertNull(c.error.get());
    }

    @Test
    void concurrentRequestAndPublishDoNotLeaveBufferedEventsUndrained(@TempDir Path dir)
            throws Exception {
        var store = new SessionStore(new InMemorySessionRepository());
        var hub = new SessionHub(store);
        var c = new Collector() {
            @Override public void onSubscribe(Flow.Subscription s) {
                this.subscription = s;
                // Demand is deliberately supplied concurrently with live publication.
            }
        };
        hub.stream(ACC, SID, 0).subscribe(c);

        int count = 4000;
        var barrier = new java.util.concurrent.CyclicBarrier(3);
        var publisher = Thread.ofVirtual().start(() -> {
            try {
                for (int i = 1; i <= count; i++) {
                    barrier.await(5, java.util.concurrent.TimeUnit.SECONDS);
                    hub.publish(ACC, SID, env(i, "tool_started"));
                    barrier.await(5, java.util.concurrent.TimeUnit.SECONDS);
                }
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        });
        var requester = Thread.ofVirtual().start(() -> {
            try {
                for (int i = 1; i <= count; i++) {
                    barrier.await(5, java.util.concurrent.TimeUnit.SECONDS);
                    c.subscription.request(1);
                    barrier.await(5, java.util.concurrent.TimeUnit.SECONDS);
                }
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        });

        for (int i = 1; i <= count; i++) {
            barrier.await(5, java.util.concurrent.TimeUnit.SECONDS);
            barrier.await(5, java.util.concurrent.TimeUnit.SECONDS);
        }
        publisher.join();
        requester.join();

        assertEquals(count, c.snapshot().size(),
            "并发 request/publish 后不得有事件留在缓冲区却无人继续 drain");

    }

    @Test
    void replaysHistoryBeforeLive(@TempDir Path dir) {
        var store = new SessionStore(new InMemorySessionRepository());
        var hub = new SessionHub(store);
        store.append(ACC, SID, env(1, "turn_started"));
        store.append(ACC, SID, env(2, "model_responded"));

        var c = new Collector();
        hub.stream(ACC, SID, 0).subscribe(c);

        assertEquals(2, c.snapshot().size(), "订阅即回放历史");
        assertTrue(c.snapshot().get(0).contains("turn_started"));

        // 之后的事件走直播
        store.append(ACC, SID, env(3, "finished"));
        hub.publish(ACC, SID, env(3, "finished"));
        assertEquals(3, c.snapshot().size());
        assertTrue(c.snapshot().get(2).contains("finished"));
    }

    /**
     * 回放期间产生的新事件不能插到旧历史前面。
     *
     * <p>订阅先注册、回放后执行；如果直播和回放共用一条队列，新 turn 的 user
     * 消息会先到，旧正文随后才到 —— 客户端会先开闸、再被旧历史污染。
     */
    @Test
    void liveEventDuringReplayStaysAfterHistory(@TempDir Path dir) {
        var store = new SessionStore(new InMemorySessionRepository());
        var hub = new SessionHub(store);
        for (int i = 1; i <= 3; i++) store.append(ACC, SID, env(i, "turn_started"));

        var published = new java.util.concurrent.atomic.AtomicBoolean();
        var c = new Collector() {
            @Override public void onNext(SseEvent item) {
                super.onNext(item);
                if (published.compareAndSet(false, true)) {
                    // 模拟回放第一条时另一线程刚好推送了新事件
                    hub.publish(ACC, SID, env(100, "finished"));
                }
            }
        };
        hub.stream(ACC, SID, 0).subscribe(c);

        var seqs = c.snapshot().stream().map(SessionHubTest::seqOf).toList();
        assertEquals(List.of(1L, 2L, 3L, 100L), seqs,
            "直播事件必须排在已回放的历史之后，实际: " + seqs);
    }

    private static long seqOf(String json) {
        var m = java.util.regex.Pattern.compile("\"seq\":(\\d+)").matcher(json);
        assertTrue(m.find(), json);
        return Long.parseLong(m.group(1));
    }

    /**
     * seq 分配与落盘不是原子的：回放里可能已有 2、3，而直播事件是更小的 1。
     * 不能用“≤ 回放最大 seq”判重，否则 1 会被静默丢掉。
     */
    @Test
    void lowerSeqLiveEventDuringReplayIsNotDropped(@TempDir Path dir) {
        var store = new SessionStore(new InMemorySessionRepository());
        var hub = new SessionHub(store);
        store.append(ACC, SID, env(2, "turn_started"));
        store.append(ACC, SID, env(3, "model_responded"));

        var c = new Collector() {
            @Override public void onNext(SseEvent item) {
                super.onNext(item);
                var data = item.data();
                if (data.contains("\"seq\":2")) {
                    hub.publish(ACC, SID, env(1, "tool_started"));
                }
            }
        };
        hub.stream(ACC, SID, 0).subscribe(c);

        var seqs = c.snapshot().stream().map(SessionHubTest::seqOf).toList();
        assertTrue(seqs.contains(1L), "较小 seq 的直播事件不能因为回放水位线被丢掉: " + seqs);
        assertEquals(3, seqs.size(), "三条事件都应到达: " + seqs);
    }

    /** 断线重连：只补 after 之后的，不重复推送。 */
    @Test
    void reconnectResumesAfterSeq(@TempDir Path dir) {
        var store = new SessionStore(new InMemorySessionRepository());
        var hub = new SessionHub(store);
        for (int i = 1; i <= 5; i++) store.append(ACC, SID, env(i, "turn_started"));

        var c = new Collector();
        hub.stream(ACC, SID, 3).subscribe(c);

        assertEquals(2, c.snapshot().size(), "只补 4、5");
        assertTrue(c.snapshot().get(0).contains("\"seq\":4"));
        assertTrue(c.snapshot().get(1).contains("\"seq\":5"));
    }

    @Test
    void historyReadFailureIsSignalledAndDetachesSubscriber(@TempDir Path dir) {
        var failingStore = (com.jujin.agent.session.SessionStorePort)
            java.lang.reflect.Proxy.newProxyInstance(
                com.jujin.agent.session.SessionStorePort.class.getClassLoader(),
                new Class<?>[] { com.jujin.agent.session.SessionStorePort.class },
                (proxy, method, args) -> {
                    if ("eventsAfter".equals(method.getName())) {
                        throw new IllegalStateException("simulated history read failure");
                    }
                    return null;
                });
        var hub = new SessionHub(failingStore);
        var c = new Collector();

        assertDoesNotThrow(() -> hub.stream(ACC, SID, 0).subscribe(c));

        assertNotNull(c.error.get(), "history read failures must be delivered through onError");
        assertTrue(c.error.get().getMessage().contains("simulated history read failure"));
        assertEquals(0, hub.subscriberCount(ACC, SID),
            "failed replay must not leave a live subscriber that receives an incomplete stream");
    }

    @Test
    void multipleSubscribersAllReceive(@TempDir Path dir) {
        var store = new SessionStore(new InMemorySessionRepository());
        var hub = new SessionHub(store);
        store.append(ACC, SID, env(1, "turn_started"));

        var a = new Collector();
        var b = new Collector();
        hub.stream(ACC, SID, 0).subscribe(a);
        hub.stream(ACC, SID, 0).subscribe(b);
        assertEquals(2, hub.subscriberCount(ACC, SID));

        hub.publish(ACC, SID, env(2, "tool_started"));
        assertEquals(2, a.snapshot().size());
        assertEquals(2, b.snapshot().size());
    }

    @Test
    void cancelStopsDelivery(@TempDir Path dir) {
        var store = new SessionStore(new InMemorySessionRepository());
        var hub = new SessionHub(store);
        store.append(ACC, SID, env(1, "turn_started"));

        var c = new Collector();
        hub.stream(ACC, SID, 0).subscribe(c);
        c.subscription.cancel();
        assertEquals(0, hub.subscriberCount(ACC, SID));

        hub.publish(ACC, SID, env(2, "finished"));
        assertEquals(1, c.snapshot().size(), "取消后不再收到");
    }

    /** 慢消费者溢出：发 resync 并关闭，**不悄悄丢事件**。 */
    @Test
    void cancellingLastSubscriberRemovesSessionBucket(@TempDir Path dir) throws Exception {
        var store = new SessionStore(new InMemorySessionRepository());
        var hub = new SessionHub(store);
        var field = SessionHub.class.getDeclaredField("subscribers");
        field.setAccessible(true);
        @SuppressWarnings("unchecked")
        var buckets = (java.util.Map<String, ?>) field.get(hub);

        for (int i = 0; i < 100; i++) {
            var c = new Collector();
            hub.stream(ACC, "session-" + i, 0).subscribe(c);
            c.subscription.cancel();
        }

        assertEquals(0, buckets.size(),
            "取消最后一个订阅者后不得为每个历史 session 保留空 Set");
    }

    @Test
    void laggingSubscriberGetsResyncAndClose(@TempDir Path dir) {
        var store = new SessionStore(new InMemorySessionRepository());
        var hub = new SessionHub(store);
        store.append(ACC, SID, env(1, "turn_started"));

        // 一个只消费一条、之后不再请求的订阅者（request(1) 后 demand 归零）：
        // 不能再用 request(0) 模拟“不消费”，新语义下 request(0) 会按 Flow 契约终止订阅。
        var lagging = new Collector() {
            @Override public void onSubscribe(Flow.Subscription s) {
                this.subscription = s;
                s.request(1);      // 只消费一条，之后缓冲只进不出
            }
        };
        hub.stream(ACC, SID, 0).subscribe(lagging);

        for (int i = 2; i <= SessionHub.BUFFER + 5; i++) {
            hub.publish(ACC, SID, env(i, "tool_started"));
        }

        assertTrue(lagging.snapshot().stream().anyMatch(d -> d.contains("resync")),
            "溢出时必须发 resync，实得: " + lagging.snapshot().size() + " 条");
        assertEquals(1, lagging.completed.get(), "并发完即关闭，让客户端重连");
        assertEquals(0, hub.subscriberCount(ACC, SID), "已移除订阅");
    }

    @Test
    void overflowResyncDoesNotRaceAnInFlightOnNext(@TempDir Path dir) throws Exception {
        var store = new SessionStore(new InMemorySessionRepository());
        var hub = new SessionHub(store);
        var entered = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        var active = new java.util.concurrent.atomic.AtomicInteger();
        var maxActive = new java.util.concurrent.atomic.AtomicInteger();
        var c = new Collector() {
            @Override public void onNext(SseEvent item) {
                int now = active.incrementAndGet();
                maxActive.accumulateAndGet(now, Math::max);
                try {
                    if (item.data().contains("\"seq\":1")) {
                        entered.countDown();
                        try { release.await(2, java.util.concurrent.TimeUnit.SECONDS); }
                        catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                    }
                    super.onNext(item);
                } finally {
                    active.decrementAndGet();
                }
            }
        };
        hub.stream(ACC, SID, 0).subscribe(c);

        var first = Thread.ofVirtual().start(() -> hub.publish(ACC, SID, env(1, "turn_started")));
        assertTrue(entered.await(1, java.util.concurrent.TimeUnit.SECONDS));
        var overflowing = Thread.ofVirtual().start(() -> {
            for (int i = 2; i <= SessionHub.BUFFER + 2; i++) {
                hub.publish(ACC, SID, env(i, "tool_started"));
            }
        });
        // Give the publisher time to fill the bounded buffer while the first onNext is
        // intentionally blocked; otherwise this test races the drain and never overflows.
        Thread.sleep(100);
        release.countDown();
        first.join();
        overflowing.join();

        assertEquals(1, maxActive.get(),
            "resync/onComplete must not be signalled concurrently with an in-flight onNext");
        assertEquals(1, c.completed.get());
    }

    /** SSE 帧的 id 用 seq —— EventSource 的 Last-Event-ID 续传就靠它。 */
    @Test
    void sseFrameCarriesSeqAsId(@TempDir Path dir) {
        var store = new SessionStore(new InMemorySessionRepository());
        var hub = new SessionHub(store);
        store.append(ACC, SID, env(7, "turn_started"));

        var c = new Collector();
        hub.stream(ACC, SID, 0).subscribe(c);
        assertEquals(1, c.snapshot().size());
        assertTrue(c.snapshot().get(0).contains("\"seq\":7"), c.snapshot().get(0));
    }

    /** 记录器写盘后广播 —— 顺序必须是"先写后推"。 */
    @Test
    void recorderBroadcastsAfterWrite(@TempDir Path dir) {
        var store = new SessionStore(new InMemorySessionRepository());
        var hub = new SessionHub(store);

        var c = new Collector();
        hub.stream(ACC, SID, 0).subscribe(c);

        var rec = new SessionRecorder(store, ACC, SID,
            e -> hub.publish(ACC, SID, e));
        rec.sink().accept(new AgentEvent.TurnStarted(1));

        assertEquals(1, c.snapshot().size(), "广播应到达");
        assertEquals(1, store.events(ACC, SID).size(), "且必须先落盘");
    }

    @Test
    void internalToolLedgerIsPinnedButNotBroadcast(@TempDir Path dir) {
        var store = new SessionStore(new InMemorySessionRepository());
        var hub = new SessionHub(store);
        var c = new Collector();
        hub.stream(ACC, SID, 0).subscribe(c);

        hub.publish(ACC, SID, env(1, "tool_ledger"));
        assertEquals(0, c.snapshot().size(), "原始工具台账不直播给客户端");

        store.append(ACC, SID, env(1, "tool_ledger"));
        hub.stream(ACC, SID, 0).subscribe(new Collector());
        assertEquals(1, store.events(ACC, SID).size(), "但仍持久化供历史恢复");
    }

    @Test
    void noSubscribersIsHarmless(@TempDir Path dir) {
        var hub = new SessionHub(new SessionStore(new InMemorySessionRepository()));
        assertDoesNotThrow(() -> hub.publish(ACC, SID, env(1, "turn_started")));
        assertEquals(0, hub.subscriberCount(ACC, SID));
    }
}
