package com.jujin.agent.cloud.adapter.market;


import com.jujin.agent.market.client.HttpGateway;
import com.jujin.agent.market.port.StockCatalogPort;
import com.jujin.agent.market.source.SourceRouteProfile;
import com.jujin.agent.storage.KLineBar;
import com.jujin.agent.storage.Market;
import com.jujin.agent.storage.StockIdentity;
import com.jujin.agent.storage.StockInfo;
import com.jujin.agent.storage.model.KlinePeriod;
import com.jujin.agent.storage.port.KlineReadPort;
import com.jujin.agent.storage.port.KlineWritePort;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import javax.net.ssl.SSLSession;

import static org.junit.jupiter.api.Assertions.*;

class CloudDataRefreshTest {

    @Test
    void refreshOneWritesTencentBarsToCloudPort() throws Exception {
        var write = new RecordingWrite();
        var derived = new FakeDerived();
        var source = new CloudDataRefresh(new EmptyRead(), write, new OneStockCatalog(),
            new FakeGateway(), derived);
        int count = source.refreshOne("600519", SourceRouteProfile.QUALITY, Set.of());
        assertEquals(1, count);
        assertEquals(1, write.bars.size());
        assertEquals(LocalDate.of(2026, 12, 4), write.bars.getFirst().date());
        assertEquals(LocalDate.of(2026, 12, 4), derived.from);
        assertEquals(LocalDate.of(2026, 12, 4), derived.to);
        assertEquals("tencent-kline", source.sources().getFirst().id());
    }

    @Test
    void refreshIndexUsesIndexSymbolAndIndexWriter() throws Exception {
        var write = new RecordingWrite();
        var gateway = new FakeGateway();
        var derived = new FakeDerived();
        var source = new CloudDataRefresh(new EmptyRead(), write, new OneStockCatalog(),
            gateway, derived);
        assertEquals(1, source.refreshIndex("000300"));
        assertTrue(gateway.lastUrl.contains("param=sh000300,day,"), gateway.lastUrl);
        assertEquals(1, write.indexBars.size());
        assertTrue(write.bars.isEmpty());
        assertEquals(LocalDate.of(2026, 12, 4), derived.from);
    }

    @Test
    void bseStockUsesBjPrefix() throws Exception {
        var gateway = new FakeGateway();
        var source = new CloudDataRefresh(new EmptyRead(), new RecordingWrite(),
            new OneStockCatalog(), gateway, null);
        source.refreshOne("830799", SourceRouteProfile.QUALITY, Set.of());
        assertTrue(gateway.lastUrl.contains("param=bj830799,day,"), gateway.lastUrl);
    }

    private static final class FakeDerived implements CloudDerivedDataRefresherPort {
        LocalDate from;
        LocalDate to;
        @Override public void schedule(LocalDate from, LocalDate to) {
            this.from = from;
            this.to = to;
        }
        @Override public void runNow() { }
    }

    private static final class FakeGateway implements HttpGateway {
        String lastUrl;

        @Override public HttpResponse<String> send(HttpRequest request) {
            lastUrl = request.uri().toString();
            String symbol = lastUrl.substring(lastUrl.indexOf("param=") + 6,
                lastUrl.indexOf(",day,"));
            String body = """
                {"code":0,"data":{"%s":{"day":[
                  ["2026-12-04","1489.88","1513","1518.51","1472.8","57515"]
                ]}}}
                """.formatted(symbol);
            return new Response(200, body);
        }
        @Override public HttpResponse<String> send(HttpRequest request, RequestOptions options) {
            return send(request);
        }
    }

    private record Response(int statusCode, String body) implements HttpResponse<String> {
        @Override public HttpRequest request() { return null; }
        @Override public Optional<HttpResponse<String>> previousResponse() { return Optional.empty(); }
        @Override public HttpHeaders headers() { return HttpHeaders.of(java.util.Map.of(), (a, b) -> true); }
        @Override public String body() { return body; }
        @Override public Optional<SSLSession> sslSession() { return Optional.empty(); }
        @Override public URI uri() { return URI.create("https://example.test"); }
        @Override public HttpClient.Version version() { return HttpClient.Version.HTTP_1_1; }
    }

    private static final class RecordingWrite implements KlineWritePort {
        final List<KLineBar> bars = new ArrayList<>();
        final List<KLineBar> indexBars = new ArrayList<>();
        @Override public int upsert(List<? extends KLineBar> bars, String code, Market market,
                                    KlinePeriod period) {
            this.bars.addAll(bars);
            return bars.size();
        }
        @Override public int upsertIndex(List<? extends KLineBar> bars, String code, Market market,
                                         KlinePeriod period) {
            this.indexBars.addAll(bars);
            return bars.size();
        }
    }

    private static final class EmptyRead implements KlineReadPort {
        @Override public List<KLineBar> query(String code, Market market, KlinePeriod period,
                                              LocalDate from, LocalDate to) { return List.of(); }
        @Override public List<KLineBar> queryRaw(String code, Market market, KlinePeriod period,
                                                 LocalDate from, LocalDate to) { return List.of(); }
        @Override public List<KLineBar> queryIndex(String code, Market market, KlinePeriod period,
                                                   LocalDate from, LocalDate to) { return List.of(); }
        @Override public Optional<LocalDate> latestDate(String code, Market market,
                                                        KlinePeriod period) { return Optional.empty(); }
        @Override public Optional<LocalDate> earliestDate(String code, Market market,
                                                          KlinePeriod period) { return Optional.empty(); }
        @Override public long count(String code, Market market, KlinePeriod period) { return 0; }
    }

    private static final class OneStockCatalog implements StockCatalogPort {
        @Override public void ensureLoaded() { }
        @Override public StockInfo getCore(StockIdentity stock) { return null; }
        @Override public StockIdentity getIdentity(String code) {
            return "600519".equals(code) ? StockIdentity.of(code, Market.CN) : null;
        }
        @Override public List<StockIdentity> search(String query, int limit) {
            return List.of(StockIdentity.of("600519", Market.CN));
        }
        @Override public int size() { return 1; }
        @Override public List<StockIdentity> allCn() {
            return List.of(StockIdentity.of("600519", Market.CN));
        }
        @Override public List<String> allCnCodes() { return List.of("600519"); }
    }
}
