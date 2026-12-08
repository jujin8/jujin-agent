package com.jujin.agent.local.market.index;

import com.jujin.agent.market.client.EastMoneyRateLimiter;
import com.jujin.agent.market.client.FuyaoClient;
import com.jujin.agent.market.client.HttpGateway;
import com.jujin.agent.market.client.SignalDataClient;
import com.jujin.agent.storage.Market;
import com.jujin.agent.storage.StockIdentity;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

class StockInfoEnricherTest {

    @Test
    void eastMoneyBoardTagsFillIndustryAndConcepts(@TempDir Path home) throws Exception {
        String body = """
            {"data":{"diff":[
              {"f12":"BK1277","f14":"白酒Ⅱ","f19":2},
              {"f12":"BK0173","f14":"贵州板块","f19":1},
              {"f12":"BK0477","f14":"酿酒概念","f19":3}
            ]}}
            """;
        var gateway = gateway(200, body);
        var limiter = new EastMoneyRateLimiter(gateway, 0);
        var enricher = new StockInfoEnricher(home,
            new FuyaoClient(gateway), new SignalDataClient(gateway, limiter));

        var entry = enricher.enrich(StockIdentity.of("600519", Market.CN));

        assertEquals("白酒Ⅱ", entry.industry());
        assertEquals(List.of("酿酒概念"), entry.conceptTags());
        var saved = Files.readString(home.resolve("market/stock_info.jsonl"));
        assertTrue(saved.contains("\"code\":\"600519\""));
        assertTrue(saved.contains("\"industry\":\"白酒Ⅱ\""));
        assertTrue(saved.contains("\"酿酒概念\""));
    }

    @Test
    void warmedOldTagsRemainAvailableForDerivedSector(@TempDir Path home) throws Exception {
        Files.createDirectories(home.resolve("market"));
        Files.writeString(home.resolve("market/stock_info.jsonl"), """
            {"_meta":{"v":1,"kind":"stock_info"}}
            {"code":"600519","industry":"白酒","conceptTags":["白酒概念"],"enrichedAt":"2026-11-13T00:00:00Z"}
            """);
        var gateway = gateway(200, "{}");
        var enricher = new StockInfoEnricher(home, new FuyaoClient(gateway),
            new SignalDataClient(gateway, new EastMoneyRateLimiter(gateway, 0)));
        enricher.warmup();

        assertNull(enricher.peekCache("600519"), "在线 TTL 过期后不应假装是新鲜缓存");
        assertNotNull(enricher.peekCacheAny("600519"), "离线派生仍应使用已持久化的分类标签");
        assertEquals("白酒", enricher.peekCacheAny("600519").industry());
    }

    private static HttpGateway gateway(int status, String body) {
        return new HttpGateway() {
            @Override public HttpResponse<String> send(HttpRequest request) { return response(request, status, body); }
            @Override public HttpResponse<String> send(HttpRequest request, RequestOptions options) { return response(request, status, body); }
        };
    }

    private static HttpResponse<String> response(HttpRequest req, int status, String body) {
        return new HttpResponse<>() {
            @Override public int statusCode() { return status; }
            @Override public HttpRequest request() { return req; }
            @Override public Optional<HttpResponse<String>> previousResponse() { return Optional.empty(); }
            @Override public HttpHeaders headers() { return HttpHeaders.of(Map.of(), (a, b) -> true); }
            @Override public String body() { return body; }
            @Override public Optional<javax.net.ssl.SSLSession> sslSession() { return Optional.empty(); }
            @Override public java.net.URI uri() { return req.uri(); }
            @Override public HttpClient.Version version() { return HttpClient.Version.HTTP_1_1; }
        };
    }
}
