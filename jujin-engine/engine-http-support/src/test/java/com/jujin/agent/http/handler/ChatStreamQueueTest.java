package com.jujin.agent.http.handler;

import com.jujin.freeway.http.sse.SseEvent;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Flow;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/** 下游取消必须转成 TurnRunner.cancel；事件不能丢。 */
class ChatStreamQueueTest {

    @Test
    void deliversAllEventsAndCompletes() {
        var queue = new ChatStreamQueue(() -> { });
        var sink = new Sink();
        queue.subscribe(sink);
        queue.offer(event("1"));
        queue.offer(event("2"));
        queue.complete();

        assertEquals(List.of("1", "2"), sink.data);
        assertTrue(sink.completed);
        assertNull(sink.error);
    }

    @Test
    void cancelInvokesTurnCancellationOnce() {
        var calls = new AtomicInteger();
        var queue = new ChatStreamQueue(calls::incrementAndGet);
        var sink = new Sink();
        queue.subscribe(sink);
        queue.offer(event("1"));
        sink.subscription.cancel();
        sink.subscription.cancel();
        queue.offer(event("2"));

        assertEquals(1, calls.get());
        assertEquals(List.of("1"), sink.data, "取消后不再交付");
    }

    private static SseEvent event(String data) {
        return new SseEvent(data, null, "test", null);
    }

    private static final class Sink implements Flow.Subscriber<SseEvent> {
        final List<String> data = new ArrayList<>();
        Flow.Subscription subscription;
        boolean completed;
        Throwable error;

        @Override public void onSubscribe(Flow.Subscription s) {
            subscription = s;
            s.request(1);
        }

        @Override public void onNext(SseEvent item) {
            data.add(item.data());
            subscription.request(1);
        }

        @Override public void onError(Throwable throwable) {
            error = throwable;
        }

        @Override public void onComplete() {
            completed = true;
        }
    }
}
