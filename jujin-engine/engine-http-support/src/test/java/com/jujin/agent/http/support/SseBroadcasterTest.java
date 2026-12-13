package com.jujin.agent.http.support;

import com.jujin.freeway.http.sse.SseEmitter;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.*;

class SseBroadcasterTest {

    private static void awaitContains(ByteArrayOutputStream out, String text) throws Exception {
        for (int i = 0; i < 100; i++) {
            if (out.toString(StandardCharsets.UTF_8).contains(text)) return;
            Thread.sleep(10);
        }
        fail("未收到 SSE 内容: " + out.toString(StandardCharsets.UTF_8));
    }

    private static String text(ByteArrayOutputStream out) {
        return out.toString(StandardCharsets.UTF_8);
    }

    @Test
    void registersBroadcastsUnregistersAndCloses() throws Exception {
        var out = new ByteArrayOutputStream();
        var emitter = new SseEmitter(out, 0);
        try (var broadcaster = new SseBroadcaster()) {
            broadcaster.register(emitter, "acct-a");
            assertEquals(1, broadcaster.size());
            assertTrue(broadcaster.isRegistered(emitter));

            broadcaster.broadcast("acct-a", "first");
            awaitContains(out, "first");

            broadcaster.unregister(emitter);
            for (int i = 0; i < 100 && broadcaster.isRegistered(emitter); i++) Thread.sleep(10);
            assertFalse(broadcaster.isRegistered(emitter));
        }
    }

    @Test
    void accountEventsOnlyReachThatAccountPlusGlobal() throws Exception {
        var outA = new ByteArrayOutputStream();
        var outB = new ByteArrayOutputStream();
        var a = new SseEmitter(outA, 0);
        var b = new SseEmitter(outB, 0);
        try (var broadcaster = new SseBroadcaster()) {
            broadcaster.register(a, "acct-a");
            broadcaster.register(b, "acct-b");

            broadcaster.broadcast("acct-a", "event-a");
            broadcaster.broadcast("acct-b", "event-b");
            broadcaster.broadcast(null, "event-global");

            awaitContains(outA, "event-a");
            awaitContains(outA, "event-global");
            awaitContains(outB, "event-b");
            awaitContains(outB, "event-global");

            Thread.sleep(100);
            assertFalse(text(outA).contains("event-b"), "A 不得收到 B 的账户事件: " + text(outA));
            assertFalse(text(outB).contains("event-a"), "B 不得收到 A 的账户事件: " + text(outB));
        }
    }

    @Test
    void nullScopeSubscriberOnlyReceivesGlobalEvents() throws Exception {
        var out = new ByteArrayOutputStream();
        var emitter = new SseEmitter(out, 0);
        try (var broadcaster = new SseBroadcaster()) {
            broadcaster.register(emitter, null);
            broadcaster.broadcast("acct-a", "event-a");
            broadcaster.broadcast(null, "event-global");

            awaitContains(out, "event-global");
            Thread.sleep(100);
            assertFalse(text(out).contains("event-a"), "无账户订阅者不得收到账户事件: " + text(out));
        }
    }

    @Test
    void sendOnlyReachesTargetEmitter() throws Exception {
        var outA = new ByteArrayOutputStream();
        var outB = new ByteArrayOutputStream();
        var a = new SseEmitter(outA, 0);
        var b = new SseEmitter(outB, 0);
        try (var broadcaster = new SseBroadcaster()) {
            broadcaster.register(a, "acct-a");
            broadcaster.register(b, "acct-b");

            broadcaster.send(a, "connected");
            awaitContains(outA, "connected");
            Thread.sleep(100);
            assertFalse(text(outB).contains("connected"), "send 不得广播给其他连接: " + text(outB));

            var unregistered = new SseEmitter(new ByteArrayOutputStream(), 0);
            broadcaster.send(unregistered, "ignored");
        }
    }

    @Test
    void broadcastWithoutClientsAndSizeAreSafe() {
        try (var broadcaster = new SseBroadcaster()) {
            broadcaster.broadcast(null, "nobody");
            broadcaster.broadcast("acct-a", "nobody-a");
            assertEquals(0, broadcaster.size());
            assertFalse(broadcaster.isRegistered(new SseEmitter(new ByteArrayOutputStream(), 0)));
        } catch (Exception e) {
            fail(e);
        }
    }
}
