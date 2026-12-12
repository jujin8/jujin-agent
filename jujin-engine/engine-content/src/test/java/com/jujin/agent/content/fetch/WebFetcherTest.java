package com.jujin.agent.content.fetch;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.*;

/** 抓取安全闸：重定向逐跳复查，响应体真正有界。 */
class WebFetcherTest {

    private HttpServer server;

    @AfterEach
    void stop() {
        if (server != null) server.stop(0);
    }

    private String base() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    private WebFetcher fetcher(Function<String, SsrfGuard.Verdict> check) {
        return new WebFetcher(HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(3))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build(), check);
    }

    @Test
    void redirectToBlockedTargetIsRejectedBeforeItIsRequested() throws Exception {
        var secretHits = new AtomicInteger();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/start", exchange -> {
            exchange.getResponseHeaders().set("Location", "/secret");
            exchange.sendResponseHeaders(302, -1);
            exchange.close();
        });
        server.createContext("/secret", exchange -> {
            secretHits.incrementAndGet();
            byte[] out = "secret".getBytes();
            exchange.sendResponseHeaders(200, out.length);
            exchange.getResponseBody().write(out);
            exchange.close();
        });
        server.start();

        var fetcher = fetcher(url -> url.endsWith("/secret")
            ? SsrfGuard.Verdict.deny("private address blocked")
            : SsrfGuard.Verdict.ok());

        var error = assertThrows(IllegalArgumentException.class,
            () -> fetcher.fetch(base() + "/start", Duration.ofSeconds(5)));
        assertTrue(error.getMessage().contains("blocked"), error.getMessage());
        assertEquals(0, secretHits.get(), "被拦的重定向目标一次都不能请求");
    }

    @Test
    void allowedRedirectIsFollowedManually() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/start", exchange -> {
            exchange.getResponseHeaders().set("Location", "/ok");
            exchange.sendResponseHeaders(302, -1);
            exchange.close();
        });
        server.createContext("/ok", exchange -> {
            byte[] out = "landed".getBytes();
            exchange.sendResponseHeaders(200, out.length);
            exchange.getResponseBody().write(out);
            exchange.close();
        });
        server.start();

        var result = fetcher(url -> SsrfGuard.Verdict.ok())
            .fetch(base() + "/start", Duration.ofSeconds(5));

        assertEquals(200, result.status());
        assertTrue(result.url().endsWith("/ok"), result.url());
        assertTrue(result.text().contains("landed"));
    }

    @Test
    void redirectLoopIsBounded() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/loop", exchange -> {
            exchange.getResponseHeaders().set("Location", "/loop");
            exchange.sendResponseHeaders(302, -1);
            exchange.close();
        });
        server.start();

        var error = assertThrows(IOException.class,
            () -> fetcher(url -> SsrfGuard.Verdict.ok())
                .fetch(base() + "/loop", Duration.ofSeconds(5)));
        assertTrue(error.getMessage().contains("重定向次数"), error.getMessage());
    }

    @Test
    void redirectChainSharesOneOverallRequestDeadline() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/r1", exchange -> {
            try { Thread.sleep(80); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            exchange.getResponseHeaders().add("Location", "/r2");
            exchange.sendResponseHeaders(302, -1);
            exchange.close();
        });
        server.createContext("/r2", exchange -> {
            try { Thread.sleep(80); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            exchange.getResponseHeaders().add("Location", "/done");
            exchange.sendResponseHeaders(302, -1);
            exchange.close();
        });
        server.createContext("/done", exchange -> {
            byte[] body = "done".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream out = exchange.getResponseBody()) { out.write(body); }
        });
        server.start();

        long started = System.nanoTime();
        assertThrows(IOException.class,
            () -> fetcher(url -> SsrfGuard.Verdict.ok())
                .fetch(base() + "/r1", Duration.ofMillis(120)));
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
        assertTrue(elapsedMs < 500,
            "redirect chain must not reset timeout at every hop, elapsed=" + elapsedMs);
    }

    @Test
    void slowStreamingBodyCannotOutliveRequestDeadline() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/slow", exchange -> {
            exchange.getResponseHeaders().set("Content-Type", "text/plain; charset=utf-8");
            exchange.sendResponseHeaders(200, 0);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write('a');
                out.flush();
                Thread.sleep(700);
                out.write('b');
                out.flush();
            } catch (IOException | InterruptedException ignored) {
                // Client closes the body when its total request deadline expires.
                Thread.currentThread().interrupt();
            } finally {
                exchange.close();
            }
        });
        server.start();

        long started = System.nanoTime();
        var error = assertThrows(IOException.class,
            () -> fetcher(url -> SsrfGuard.Verdict.ok())
                .fetch(base() + "/slow", Duration.ofMillis(120)));
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);

        assertTrue(error.getMessage().contains("超时"), error.getMessage());
        assertTrue(elapsedMs < 1_000, "body read must obey the request deadline, elapsed=" + elapsedMs);
    }

    @Test
    void oversizedBodyStopsAtHardLimit() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/big", exchange -> {
            exchange.getResponseHeaders().set("Content-Type", "text/plain; charset=utf-8");
            exchange.sendResponseHeaders(200, 0);       // chunked: no Content-Length
            try (OutputStream out = exchange.getResponseBody()) {
                byte[] chunk = "x".repeat(8192).getBytes();
                int total = WebFetcher.MAX_BYTES + 8192;
                for (int sent = 0; sent < total; sent += chunk.length) out.write(chunk);
                out.flush();
            } catch (IOException ignored) {
                // client 读满后主动断开，服务端写失败是预期的
            }
            exchange.close();
        });
        server.start();

        var result = fetcher(url -> SsrfGuard.Verdict.ok())
            .fetch(base() + "/big", Duration.ofSeconds(15));

        assertEquals(WebFetcher.MAX_BYTES, result.bytes(), "只能读硬上限，不能把整个响应先吞进内存");
        assertTrue(result.truncated(), "截断必须显式告诉调用方");
    }
}
