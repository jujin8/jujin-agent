package com.jujin.agent.cli;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/** 外部关闭句柄必须能唤醒阻塞中的 SSE readLine（审批 follower 超时收口）。 */
class SessionEventClientControlTest {

    @Test
    void closeUnblocksBlockedEventStream() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var frameSeen = new CountDownLatch(1);
        server.createContext("/api/sessions/s-1/events", exchange -> {
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            exchange.getResponseBody().write(("data: {\"v\":1,\"seq\":1,\"type\":\"turn_state\","
                + "\"at\":1,\"data\":{\"state\":\"IDLE\"}}\n\n")
                .getBytes(StandardCharsets.UTF_8));
            exchange.getResponseBody().flush();
            try { Thread.sleep(3000); } catch (InterruptedException ignored) { }
            exchange.close();
        });
        server.start();
        var client = new SessionEventClient("http://127.0.0.1:" + server.getAddress().getPort());
        var control = new SessionEventClient.StreamControl();
        var failure = new AtomicReference<Throwable>();
        var follower = Thread.ofVirtual().start(() -> {
            try {
                client.stream("local", "s-1",
                    new SessionEventClient.Options(0, 2, 100, seq -> { }, () -> false),
                    frame -> frameSeen.countDown(), control);
            } catch (Throwable t) {
                failure.set(t);
            }
        });

        assertTrue(frameSeen.await(2, TimeUnit.SECONDS), "应先收到一帧");
        control.close();
        assertTrue(follower.join(java.time.Duration.ofSeconds(2)),
            "关闭 control 后 follower 必须退出，不能挂在空流上");
        assertNull(failure.get(), "主动关闭不应被当成流错误: " + failure.get());
        server.stop(0);
    }
}
