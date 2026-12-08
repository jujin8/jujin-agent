package com.jujin.agent.local.market.client;

import com.jujin.agent.market.client.SinaAdjFactorClient;

import com.jujin.agent.market.client.HttpGateway;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 幅度源（新浪 qfq.js）客户端的"不静默"契约回归。
 *
 * <p>事故链（2026-10-16 核验）：{@code parse()} 早期在响应体异常（拦截页/限流/接口
 * 变更）时返回<b>空列表</b>，调用方把"幅度源不可用"当成"该股无复权事件"，合并推导
 * 静默退化为纯东财口径；结果与磁盘同内容 → 判"无变化" → 不写盘也不计异常，
 * 整批全市场重推"0 异常 0 变化"却毫无效果。故本类钉住三条契约：
 * <ol>
 *   <li>非 qfq.js 载荷 → 抛 IOException（绝不静默返回空）</li>
 *   <li>合法空响应 {@code {"total":0,"data":[]}} → 空列表（确实无事件）</li>
 *   <li>HTTP 非 200 → 抛 IOException</li>
 * </ol>
 */
class SinaAdjFactorClientTest {

    @Test
    void nonQfqPayloadThrowsInsteadOfSilentEmpty() {
        var client = new SinaAdjFactorClient(gateway(200, "<html><body>访问过于频繁，请稍后再试</body></html>"));
        var ex = assertThrows(IOException.class, () -> client.fetchCn("600519"));
        assertTrue(ex.getMessage().contains("非预期响应"), "异常须指明载荷异常: " + ex.getMessage());
    }

    @Test
    void legitEmptyPayloadReturnsEmptyList() throws Exception {
        var body = "var sh600000qfq={\"total\":0,\"data\":[]};";
        assertTrue(new SinaAdjFactorClient(gateway(200, body)).fetchCn("600000").isEmpty(),
            "合法空响应 = 该股确实无复权事件，不是异常");
    }

    @Test
    void non200Throws() {
        var client = new SinaAdjFactorClient(gateway(503, ""));
        assertThrows(IOException.class, () -> client.fetchCn("600519"));
    }

    @Test
    void pointsAreAscendingAndNonPositiveFiltered() throws Exception {
        // 接口按倒序返回；f<=0 的点（异常值）必须过滤
        var body = "var sh600519qfq={\"total\":3,\"data\":["
            + "{\"d\":\"2024-04-30\",\"f\":\"1.0485\"},"
            + "{\"d\":\"2023-04-26\",\"f\":\"-1.0\"},"
            + "{\"d\":\"2022-06-30\",\"f\":\"1.1142\"}]};";
        var pts = new SinaAdjFactorClient(gateway(200, body)).fetchCn("600519");
        assertEquals(2, pts.size(), "负值点必须过滤");
        assertEquals(LocalDate.of(2022, 6, 30), pts.get(0).date());
        assertEquals(LocalDate.of(2024, 4, 30), pts.get(1).date());
        assertTrue(pts.get(0).date().isBefore(pts.get(1).date()), "必须翻转为升序");
    }

    // ── 桩 ──────────────────────────────────────────────────────────

    private static HttpGateway gateway(int status, String body) {
        return new HttpGateway() {
            @Override public HttpResponse<String> send(HttpRequest request) {
                return response(request, status, body);
            }
            @Override public HttpResponse<String> send(HttpRequest request, RequestOptions options) {
                return response(request, status, body);
            }
        };
    }

    private static HttpResponse<String> response(HttpRequest req, int status, String body) {
        return new HttpResponse<>() {
            @Override public int statusCode() { return status; }
            @Override public HttpRequest request() { return req; }
            @Override public Optional<HttpResponse<String>> previousResponse() { return Optional.empty(); }
            @Override public HttpHeaders headers() { return HttpHeaders.of(java.util.Map.of(), (a, b) -> true); }
            @Override public String body() { return body; }
            @Override public Optional<javax.net.ssl.SSLSession> sslSession() { return Optional.empty(); }
            @Override public java.net.URI uri() { return req.uri(); }
            @Override public HttpClient.Version version() { return HttpClient.Version.HTTP_1_1; }
        };
    }
}
