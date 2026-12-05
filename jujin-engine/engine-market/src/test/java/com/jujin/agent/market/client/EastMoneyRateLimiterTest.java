package com.jujin.agent.market.client;

import org.junit.jupiter.api.Test;

import javax.net.ssl.SSLSession;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class EastMoneyRateLimiterTest {

    private static HttpResponse<String> response(HttpRequest request, int status) {
        return new HttpResponse<>() {
            public int statusCode() { return status; }
            public HttpRequest request() { return request; }
            public Optional<HttpResponse<String>> previousResponse() { return Optional.empty(); }
            public HttpHeaders headers() { return HttpHeaders.of(Map.of(), (a, b) -> true); }
            public String body() { return "body-" + status; }
            public Optional<SSLSession> sslSession() { return Optional.empty(); }
            public URI uri() { return request.uri(); }
            public HttpClient.Version version() { return HttpClient.Version.HTTP_1_1; }
        };
    }

    private static final class FakeGateway implements HttpGateway {
        private final int status;
        private final AtomicInteger calls = new AtomicInteger();

        FakeGateway(int status) { this.status = status; }

        @Override public HttpResponse<String> send(HttpRequest request) {
            calls.incrementAndGet();
            return response(request, status);
        }

        @Override public HttpResponse<String> send(HttpRequest request, RequestOptions options) {
            return send(request);
        }
    }

    private static HttpRequest request() {
        return HttpRequest.newBuilder(URI.create("https://push2.eastmoney.com/api"))
            .timeout(Duration.ofSeconds(2)).GET().build();
    }

    @Test
    void successAnd403DoNotRetry() throws Exception {
        var ok = new FakeGateway(200);
        assertEquals(200, new EastMoneyRateLimiter(ok, 0).send(request()).statusCode());
        assertEquals(1, ok.calls.get());

        var forbidden = new FakeGateway(403);
        assertEquals(403, new EastMoneyRateLimiter(forbidden, 0).send(request()).statusCode());
        assertEquals(1, forbidden.calls.get());
    }

    @Test
    void serverErrorsRetryUpToThreeTimes() throws Exception {
        var gateway = new FakeGateway(500);
        var limiter = new EastMoneyRateLimiter(gateway, 0);
        assertEquals(500, limiter.send(request()).statusCode());
        assertEquals(3, gateway.calls.get());
        limiter.reset();
    }
}
