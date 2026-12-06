package com.jujin.agent.market.collect;

import com.jujin.agent.market.client.EastMoneyRateLimiter;
import com.jujin.agent.market.client.HttpGateway;
import com.jujin.agent.storage.model.SectorEntry;
import com.jujin.agent.storage.port.SectorWritePort;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import javax.net.ssl.SSLSession;

import static org.junit.jupiter.api.Assertions.*;

class SectorBoardCollectorTest {

    @Test
    void collectsAndNormalizesIndustryAndConceptBoards() throws Exception {
        var writer = new RecordingWriter();
        var collector = new SectorBoardCollector(
            new EastMoneyRateLimiter(new StubGateway(), 0), writer);
        assertEquals(2, collector.collect(LocalDate.of(2026, 12, 4), 200));
        assertEquals(2, writer.entries.size());

        var industry = writer.entries.getFirst();
        assertEquals("白酒", industry.name());
        assertEquals(2.5, industry.changePct(), 1e-9);
        assertEquals(7, industry.stockCount(), "f104+f105+f106");
        assertEquals("贵州茅台", industry.leader());
    }

    private static final class RecordingWriter implements SectorWritePort {
        final List<SectorEntry> entries = new ArrayList<>();
        @Override public void append(String source, String type, LocalDate date,
                                     List<SectorEntry> sectors) {
            entries.addAll(sectors);
        }
    }

    private static final class StubGateway implements HttpGateway {
        @Override public HttpResponse<String> send(HttpRequest request) {
            String fs = request.uri().getQuery();
            String body = fs != null && fs.contains("m:90+t:2")
                ? """
                  {"data":{"diff":[
                    {"f3":2.5,"f12":"BK0475","f14":"白酒","f104":5,"f105":1,"f106":1,
                     "f128":"贵州茅台"}
                  ]}}
                  """
                : """
                  {"data":{"diff":[
                    {"f3":-1.2,"f12":"BK0816","f14":"新能源","f104":2,"f105":3,"f106":0,
                     "f128":"宁德时代"}
                  ]}}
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
