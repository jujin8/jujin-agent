package com.jujin.agent.market.client;

import java.io.IOException;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;

/** 默认 HTTP gateway：复用共享 HttpExecutor（连接池/超时/重试）。 */
final class HttpGateways {
    private HttpGateways() {}

    static HttpGateway shared() {
        return new HttpGateway() {
            @Override public HttpResponse<String> send(HttpRequest request)
                    throws IOException, InterruptedException {
                return HttpExecutor.send(request,
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            }

            @Override public HttpResponse<String> send(HttpRequest request, RequestOptions options)
                    throws IOException, InterruptedException {
                return send(request);
            }
        };
    }
}
