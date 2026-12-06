package com.jujin.agent.cloud;

import com.jujin.agent.market.client.EastMoneyRateLimiter;
import com.jujin.agent.market.client.HttpGateway;
import com.jujin.agent.market.client.SignalDataClient;
import com.jujin.agent.market.index.StockCatalogPort;
import com.jujin.agent.storage.Market;
import com.jujin.agent.storage.StockIdentity;
import com.jujin.agent.storage.StockInfo;
import com.jujin.agent.storage.port.ConsensusPort;
import com.jujin.agent.storage.port.ConsensusRecord;
import com.jujin.agent.storage.port.ConsensusWritePort;
import com.jujin.agent.storage.port.Snapshot;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import javax.net.ssl.SSLSession;

import static org.junit.jupiter.api.Assertions.*;

class CloudConsensusCollectorTest {

    @Test
    void collectsStaleConsensusAndWritesNormalizedRecords() {
        var writer = new RecordingWriter();
        var gateway = new StubGateway();
        var client = new SignalDataClient(gateway,
            new EastMoneyRateLimiter(gateway, 0));
        var collector = new CloudConsensusCollector(client, new OneCodeCatalog(),
            new EmptyReader(), writer);
        assertEquals(1, collector.collectStale(7));
        assertEquals(1, writer.byCode.size());
        var records = writer.byCode.get("600519");
        assertEquals(2, records.size());
        assertEquals(20, records.getFirst().analystCount());
        assertEquals(10.5, records.getFirst().eps());
        assertEquals("2026", records.getFirst().fiscalYear());
    }

    private static final class RecordingWriter implements ConsensusWritePort {
        final Map<String, List<ConsensusRecord>> byCode = new java.util.LinkedHashMap<>();
        @Override public void append(String code, LocalDate fetchDate,
                                     List<ConsensusRecord> records) {
            byCode.put(code, records);
        }
    }

    private static final class EmptyReader implements ConsensusPort {
        @Override public List<Snapshot> querySnapshots(String code, LocalDate asOf) {
            return List.of();
        }
    }

    private static final class OneCodeCatalog implements StockCatalogPort {
        @Override public void ensureLoaded() { }
        @Override public StockInfo getCore(StockIdentity stock) {
            return StockInfo.fromIdentity(stock, "");
        }
        @Override public StockIdentity getIdentity(String code) {
            return "600519".equals(code) ? StockIdentity.of(code, Market.CN) : null;
        }
        @Override public List<StockIdentity> search(String query, int limit) { return List.of(); }
        @Override public int size() { return 1; }
        @Override public List<StockIdentity> allCn() {
            return List.of(StockIdentity.of("600519", Market.CN));
        }
        @Override public List<String> allCnCodes() { return List.of("600519"); }
    }

    private static final class StubGateway implements HttpGateway {
        @Override public HttpResponse<String> send(HttpRequest request) {
            String body = """
                {"pjtj":[{"RATING_ORG_NUM":20}],
                 "yctj_chart":[
                   {"YEAR":"2026","EPS":10.5,"PE":25.0},
                   {"YEAR":"2027","EPS":12.0,"PE":22.0}
                 ]}
                """;
            return new Response(200, body);
        }
        @Override public HttpResponse<String> send(HttpRequest request, RequestOptions options) {
            return send(request);
        }
    }

    private record Response(int statusCode, String body) implements HttpResponse<String> {
        @Override public HttpRequest request() { return null; }
        @Override public Optional<HttpResponse<String>> previousResponse() { return Optional.empty(); }
        @Override public HttpHeaders headers() { return HttpHeaders.of(Map.of(), (a, b) -> true); }
        @Override public String body() { return body; }
        @Override public Optional<SSLSession> sslSession() { return Optional.empty(); }
        @Override public URI uri() { return URI.create("https://example.test"); }
        @Override public HttpClient.Version version() { return HttpClient.Version.HTTP_1_1; }
    }
}
