package com.jujin.agent.market.client;

import com.jujin.agent.storage.DataUtils;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

/**
 * 东方财富 datacenter 接口的公共请求样板 —— UA/Referer/超时/非 200 处理**只写一份**。
 *
 * <p>{@link ValuationClient} 与 {@link MarginClient} 此前各自手搭同一套请求头；
 * 一处改了 Referer 或错误分类，另一处不会跟着变。
 */
final class EastMoneyHttp {

    private static final String REFERER = "https://data.eastmoney.com/";

    private EastMoneyHttp() {}

    static HttpRequest get(String url, Duration timeout) {
        return HttpRequest.newBuilder(URI.create(url))
            .timeout(timeout)
            .header("User-Agent", DataUtils.UA)
            .header("Referer", REFERER)
            .GET().build();
    }

    /** 非 200 统一抛 IO；{@code api} 只用于错误文案（valuation/margin）。 */
    static String bodyOrThrow(HttpResponse<String> response, String api) throws IOException {
        if (response.statusCode() != 200) {
            throw new IOException(api + " API error " + response.statusCode());
        }
        return response.body();
    }
}
