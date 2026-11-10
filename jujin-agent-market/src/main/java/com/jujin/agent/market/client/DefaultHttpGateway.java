package com.jujin.agent.market.client;

import com.jujin.freeway.ioc.annotation.Inject;
import com.jujin.freeway.ioc.annotation.Symbol;

import java.io.IOException;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;

/**
 * {@link HttpGateway} 默认实现——单例、无状态。
 *
 * <p>传输执行委托 {@link HttpExecutor}（共享连接池 + 读超时补丁 + 按源限流），
 * 本类只持有 IoC 配置的重试选项（次数/退避基准），指数退避由 {@link HttpExecutor} 计算。
 */
public final class DefaultHttpGateway implements HttpGateway {

    private final RequestOptions defaults;

    @Inject
    public DefaultHttpGateway(
        @Symbol("${http.maxAttempts:2}") int maxAttempts,
        @Symbol("${http.retryBackoffMs:500}") long retryBackoffMs
    ) {
        this.defaults = new RequestOptions(maxAttempts, retryBackoffMs);
    }

    @Override
    public HttpResponse<String> send(HttpRequest request) throws IOException, InterruptedException {
        return send(request, defaults);
    }

    @Override
    public HttpResponse<String> send(HttpRequest request, RequestOptions options)
        throws IOException, InterruptedException {
        return HttpExecutor.send(request,
            HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8),
            options.maxAttempts(), options.backoffMillis());
    }
}
