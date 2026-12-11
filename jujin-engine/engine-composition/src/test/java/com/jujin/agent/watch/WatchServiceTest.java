package com.jujin.agent.watch;

import com.jujin.agent.session.InMemorySessionRepository;
import com.jujin.agent.account.port.AccountDirectoryPort;
import com.jujin.agent.runtime.event.EventProtocol;
import com.jujin.agent.runtime.event.SessionEventType;
import com.jujin.agent.session.SessionStore;
import com.jujin.agent.storage.AccountContext;
import com.jujin.agent.storage.Market;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class WatchServiceTest {
    private static final String ACC = "local";

    private static WatchEvent event(String id, String code) {
        return new WatchEvent(id, WatchEvent.Kind.PRICE, ACC, code, "测试", Market.CN,
            "test", Instant.parse("2026-11-16T02:00:00Z"), "测试事件", Map.of());
    }

    private static AccountDirectoryPort directory() {
        return new AccountDirectoryPort() {
            @Override public Optional<AccountContext> find(String accountId) {
                return ACC.equals(accountId) ? Optional.of(AccountContext.local()) : Optional.empty();
            }
            @Override public List<AccountContext> list() { return List.of(AccountContext.local()); }
        };
    }

    private static WatchService service(SessionStore store, WatchReviewer reviewer,
                                        long minIntervalMs) {
        return service(store, reviewer, minIntervalMs, 10);
    }

    private static WatchService service(SessionStore store, WatchReviewer reviewer,
                                        long minIntervalMs, long mergeWindowMs) {
        return new WatchService(store, directory(), reviewer,
            Clock.fixed(Instant.parse("2026-11-16T02:00:00Z"), ZoneOffset.UTC),
            mergeWindowMs, minIntervalMs, 20);
    }

    private static WatchReviewer rejectingReviewer() {
        return (account, events) -> {
            throw new AssertionError("本轮不应触发复核: " + events.size());
        };
    }

    @Test
    void ingestsOnceAndPersistsEvent(@TempDir java.nio.file.Path dir) throws Exception {
        var store = new SessionStore(new InMemorySessionRepository());
        var calls = new CopyOnWriteArrayList<List<WatchEvent>>();
        var latch = new CountDownLatch(1);
        WatchReviewer reviewer = (account, events) -> {
            calls.add(List.copyOf(events));
            latch.countDown();
            return new WatchReviewer.ReviewResult(true, "确认", "", "t_watch");
        };
        try (var service = service(store, reviewer, 0)) {
            assertTrue(service.ingest(event("e1", "600519")));
            service.flush(ACC);
            assertTrue(latch.await(2, TimeUnit.SECONDS));
            assertFalse(service.ingest(event("e1", "600519")), "同一 eventId 不得重复入库");

            var events = awaitReview(store);
            assertEquals(1, events.stream().filter(e -> SessionEventType.WATCH_EVENT.type()
                .equals(e.type())).count());
            var reviews = events.stream().filter(e -> SessionEventType.WATCH_REVIEW.type()
                .equals(e.type())).toList();
            assertEquals(1, reviews.size());
            assertEquals(true, reviews.get(0).data().get("ok"));
            assertEquals(1, calls.size());
        }
    }

    @Test
    void mergesEventsIntoOneReviewBatch(@TempDir java.nio.file.Path dir) throws Exception {
        var store = new SessionStore(new InMemorySessionRepository());
        var batches = new CopyOnWriteArrayList<List<WatchEvent>>();
        var latch = new CountDownLatch(1);
        WatchReviewer reviewer = (account, events) -> {
            batches.add(List.copyOf(events));
            latch.countDown();
            return new WatchReviewer.ReviewResult(true, "确认", "", "t_watch");
        };
        try (var service = service(store, reviewer, 0)) {
            service.ingest(event("e1", "600519"));
            service.ingest(event("e2", "000001"));
            service.flush(ACC);
            assertTrue(latch.await(2, TimeUnit.SECONDS));
            assertEquals(1, batches.size());
            assertEquals(2, batches.get(0).size());
        }
    }

    @Test
    void minIntervalKeepsNextEventPending(@TempDir java.nio.file.Path dir) throws Exception {
        var store = new SessionStore(new InMemorySessionRepository());
        var calls = new ArrayList<List<WatchEvent>>();
        WatchReviewer reviewer = (account, events) -> {
            calls.add(List.copyOf(events));
            return new WatchReviewer.ReviewResult(true, "确认", "", "t_watch");
        };
        try (var service = service(store, reviewer, 60_000)) {
            service.ingest(event("e1", "600519"));
            service.flush(ACC);
            long deadline = System.currentTimeMillis() + 2000;
            while (calls.isEmpty() && System.currentTimeMillis() < deadline) Thread.sleep(10);
            assertEquals(1, calls.size());

            service.ingest(event("e2", "000001"));
            service.flush(ACC);
            Thread.sleep(100);
            assertEquals(1, calls.size(), "最小间隔内不得再开一轮");
            assertEquals(1, ((Number) service.snapshot(ACC).get("pending")).intValue());
            assertEquals(1, ((Number) service.snapshot(ACC).get("reviewsToday")).intValue());
        }
    }

    @Test
    void reviewFailureIsRecordedNotThrown(@TempDir java.nio.file.Path dir) throws Exception {
        var store = new SessionStore(new InMemorySessionRepository());
        var latch = new CountDownLatch(1);
        WatchReviewer reviewer = (account, events) -> {
            latch.countDown();
            throw new IllegalStateException("模型失败");
        };
        try (var service = service(store, reviewer, 0)) {
            assertDoesNotThrow(() -> {
                service.ingest(event("e1", "600519"));
                service.flush(ACC);
            });
            assertTrue(latch.await(2, TimeUnit.SECONDS));
            var review = awaitReview(store).stream()
                .filter(e -> SessionEventType.WATCH_REVIEW.type().equals(e.type()))
                .findFirst().orElseThrow();
            assertEquals(false, review.data().get("ok"));
            assertTrue(String.valueOf(review.data().get("error")).contains("模型失败"));
        }
    }

    @Test
    void pendingIsRestoredFromEventStreamAfterRestart(@TempDir java.nio.file.Path dir)
            throws Exception {
        var store = new SessionStore(new InMemorySessionRepository());
        // 第一个进程：事件已落事件流，但合并窗口内直接退出（不 flush）。
        try (var first = service(store, rejectingReviewer(), 0, 60_000)) {
            assertTrue(first.ingest(event("e1", "600519")));
        }

        var batches = new CopyOnWriteArrayList<List<WatchEvent>>();
        var latch = new CountDownLatch(1);
        WatchReviewer reviewer = (account, events) -> {
            batches.add(List.copyOf(events));
            latch.countDown();
            return new WatchReviewer.ReviewResult(true, "确认", "", "t_watch");
        };
        try (var second = service(store, reviewer, 0, 10)) {
            second.resumePending();
            assertTrue(latch.await(3, TimeUnit.SECONDS), "重启后应恢复 pending 并复核");
            assertEquals(List.of("e1"),
                batches.get(0).stream().map(WatchEvent::eventId).toList());
            awaitReview(store);
            assertEquals(0, ((Number) second.snapshot(ACC).get("pending")).intValue(),
                "复核完成后 pending 必须清空");
        }
    }

    @Test
    void reviewedEventsAreNotRestored(@TempDir java.nio.file.Path dir) throws Exception {
        var store = new SessionStore(new InMemorySessionRepository());
        var latch = new CountDownLatch(1);
        WatchReviewer reviewer = (account, events) -> {
            latch.countDown();
            return new WatchReviewer.ReviewResult(true, "确认", "", "t_watch");
        };
        try (var first = service(store, reviewer, 0)) {
            first.ingest(event("e1", "600519"));
            first.flush(ACC);
            assertTrue(latch.await(2, TimeUnit.SECONDS));
            awaitReview(store);
        }

        var calls = new CopyOnWriteArrayList<List<WatchEvent>>();
        try (var second = service(store, (account, events) -> {
            calls.add(List.copyOf(events));
            return new WatchReviewer.ReviewResult(true, "确认", "", "t_watch");
        }, 0)) {
            second.resumePending();
            Thread.sleep(300);
            assertTrue(calls.isEmpty(), "已复核事件不得重新进入 pending");
            assertEquals(0, ((Number) second.snapshot(ACC).get("pending")).intValue());
        }
    }

    @Test
    void skippedEventsFromDailyLimitAreNotRestored(@TempDir java.nio.file.Path dir)
            throws Exception {
        var store = new SessionStore(new InMemorySessionRepository());
        try (var first = service(store, rejectingReviewer(), 0, 60_000)) {
            assertTrue(first.ingest(event("e1", "600519")));
            assertTrue(first.ingest(event("e2", "000001")));
        }
        // 模拟“每日上限跳过”：review 记录了 e1，ok=false。
        var skipped = new java.util.LinkedHashMap<String, Object>();
        skipped.put("eventIds", List.of("e1"));
        skipped.put("ok", false);
        skipped.put("text", "");
        skipped.put("error", "今日复核次数已达上限");
        skipped.put("startedAt", 1_760_000_000_000L);
        skipped.put("finishedAt", 1_760_000_001_000L);
        store.appendNext(ACC, WatchService.SESSION_ID, seq -> new EventProtocol.Envelope(
            EventProtocol.VERSION, seq, SessionEventType.WATCH_REVIEW.type(),
            1_760_000_001_000L, skipped), null);

        var batches = new CopyOnWriteArrayList<List<WatchEvent>>();
        var latch = new CountDownLatch(1);
        try (var second = service(store, (account, events) -> {
            batches.add(List.copyOf(events));
            latch.countDown();
            return new WatchReviewer.ReviewResult(true, "确认", "", "t_watch");
        }, 0, 10)) {
            second.resumePending();
            assertTrue(latch.await(3, TimeUnit.SECONDS));
            assertEquals(List.of("e2"),
                batches.get(0).stream().map(WatchEvent::eventId).toList(),
                "已因上限跳过的事件不得重新 pending");
        }
    }

    @Test
    void brokenWatchEventIsSkippedOnRestore(@TempDir java.nio.file.Path dir) throws Exception {
        var store = new SessionStore(new InMemorySessionRepository());
        try (var first = service(store, rejectingReviewer(), 0, 60_000)) {
            assertTrue(first.ingest(event("e1", "600519")));
        }
        // 损坏事件：未知 kind，恢复时必须跳过而不是抛异常。
        store.appendNext(ACC, WatchService.SESSION_ID, seq -> new EventProtocol.Envelope(
            EventProtocol.VERSION, seq, SessionEventType.WATCH_EVENT.type(),
            System.currentTimeMillis(),
            Map.of("eventId", "broken", "kind", "NOT_A_KIND",
                "accountId", ACC, "code", "600519")), null);

        var batches = new CopyOnWriteArrayList<List<WatchEvent>>();
        var latch = new CountDownLatch(1);
        try (var second = service(store, (account, events) -> {
            batches.add(List.copyOf(events));
            latch.countDown();
            return new WatchReviewer.ReviewResult(true, "确认", "", "t_watch");
        }, 0, 10)) {
            assertDoesNotThrow(second::resumePending);
            assertTrue(latch.await(3, TimeUnit.SECONDS));
            assertEquals(List.of("e1"),
                batches.get(0).stream().map(WatchEvent::eventId).toList(),
                "损坏事件应被跳过，正常事件仍恢复");
        }
    }

    /** 复核结果由虚拟线程异步写盘；等到事件流里出现 WATCH_REVIEW 再断言，避免读写竞态。 */
    private static List<EventProtocol.Envelope> awaitReview(SessionStore store)
        throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        List<EventProtocol.Envelope> events;
        do {
            events = store.events(ACC, WatchService.SESSION_ID);
            if (events.stream().anyMatch(e ->
                SessionEventType.WATCH_REVIEW.type().equals(e.type()))) {
                return events;
            }
            Thread.sleep(10);
        } while (System.nanoTime() < deadline);
        return events;
    }
}
