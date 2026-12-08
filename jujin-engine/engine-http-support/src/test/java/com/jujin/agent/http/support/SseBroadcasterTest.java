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

    @Test
    void registersBroadcastsUnregistersAndCloses() throws Exception {
        var out = new ByteArrayOutputStream();
        var emitter = new SseEmitter(out, 0);
        try (var broadcaster = new SseBroadcaster()) {
            broadcaster.register(emitter);
            assertEquals(1, broadcaster.size());
            assertTrue(broadcaster.isRegistered(emitter));

            broadcaster.broadcast("first");
            awaitContains(out, "first");

            broadcaster.unregister(emitter);
            for (int i = 0; i < 100 && broadcaster.isRegistered(emitter); i++) Thread.sleep(10);
            assertFalse(broadcaster.isRegistered(emitter));
        }
    }

    @Test
    void broadcastWithoutClientsAndSizeAreSafe() {
        try (var broadcaster = new SseBroadcaster()) {
            broadcaster.broadcast("nobody");
            assertEquals(0, broadcaster.size());
            assertFalse(broadcaster.isRegistered(new SseEmitter(new ByteArrayOutputStream(), 0)));
        } catch (Exception e) {
            fail(e);
        }
    }
}
