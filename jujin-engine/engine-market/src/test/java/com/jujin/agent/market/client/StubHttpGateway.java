package com.jujin.agent.market.client;

import javax.net.ssl.SSLSession;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

/** 无网络 HTTP gateway：固定状态/响应体，记录调用次数。 */
public final class StubHttpGateway implements HttpGateway {
    private final int status;
    private final String body;
    final AtomicInteger calls = new AtomicInteger();

    public StubHttpGateway(int status, String body) {
        this.status = status;
        this.body = body;
    }

    @Override public HttpResponse<String> send(HttpRequest request) {
        calls.incrementAndGet();
        return response(request, status, body);
    }

    @Override public HttpResponse<String> send(HttpRequest request, RequestOptions options) {
        return send(request);
    }

    public static HttpResponse<String> response(HttpRequest request, int status, String body) {
        return new HttpResponse<>() {
            public int statusCode() { return status; }
            public HttpRequest request() { return request; }
            public Optional<HttpResponse<String>> previousResponse() { return Optional.empty(); }
            public HttpHeaders headers() { return HttpHeaders.of(Map.of(), (a, b) -> true); }
            public String body() { return body; }
            public Optional<SSLSession> sslSession() { return Optional.empty(); }
            public URI uri() { return request.uri(); }
            public HttpClient.Version version() { return HttpClient.Version.HTTP_1_1; }
        };
    }
}
