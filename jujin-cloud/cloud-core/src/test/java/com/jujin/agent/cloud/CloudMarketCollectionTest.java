package com.jujin.agent.cloud;

import com.jujin.agent.cloud.adapter.market.CloudDataRefresh;
import com.jujin.agent.cloud.adapter.market.CloudMarketCollection;


import com.jujin.agent.cloud.store.market.CloudDataVersionStore;
import com.jujin.agent.cloud.store.CloudDatabase;
import com.jujin.agent.cloud.store.market.PostgresMarginStore;
import com.jujin.agent.cloud.store.market.PostgresValuationStore;
import com.jujin.agent.market.client.HttpGateway;
import com.jujin.agent.market.client.MarginClient;
import com.jujin.agent.market.client.ValuationClient;
import com.jujin.agent.market.port.StockCatalogPort;
import com.jujin.agent.storage.KLineBar;
import com.jujin.agent.storage.Market;
import com.jujin.agent.storage.StockIdentity;
import com.jujin.agent.storage.StockInfo;
import com.jujin.agent.storage.model.KlinePeriod;
import com.jujin.agent.storage.port.KlineReadPort;
import com.jujin.agent.storage.port.KlineWritePort;
import com.jujin.freeway.commons.coercion.CoercerDefault;
import com.jujin.freeway.db.Row;
import com.jujin.freeway.ioc.symbol.SymbolProvider;
import com.jujin.freeway.ioc.symbol.SymbolSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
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

class CloudMarketCollectionTest {

    private static final List<String> CODES = List.of("300686", "601198");

    private CloudDatabase db;
    private PostgresMarginStore margins;
    private PostgresValuationStore valuations;
    private CloudMarketCollection collection;

    @BeforeEach
    void setUp() {
        PostgresTestSupport.configure();
        db = new CloudDatabase(SymbolSource.of(new CoercerDefault(),
            SymbolProvider.systemProperties()));
        var versions = new CloudDataVersionStore(db);
        margins = new PostgresMarginStore(db, versions);
        valuations = new PostgresValuationStore(db, versions);
        var gateway = new EastMoneyStub();
        var catalog = new TwoCodeCatalog();
        var refresh = new CloudDataRefresh(new EmptyRead(), new NoopWrite(), catalog,
            gateway, null);
        collection = new CloudMarketCollection(refresh, catalog, null, (f, t) -> 0, null,
            new MarginClient(gateway), new ValuationClient(gateway),
            margins, margins, valuations, valuations);
    }

    @AfterEach
    void tearDown() {
        if (db != null) db.close();
        PostgresTestSupport.clear();
    }

    @Test
    void marginAndValuationFetchAndWriteToPostgres() {
        assertEquals(4, collection.margin());
        assertEquals(2, count("cloud_margin", "300686"));
        assertEquals("2026-12-05", margins.latestDate("300686").orElseThrow().toString());

        assertEquals(4, collection.valuation());
        assertEquals(2, count("cloud_valuation", "601198"));
        assertEquals("2026-12-05", valuations.latestDate("601198").orElseThrow().toString());
    }

    private int count(String table, String code) {
        return Math.toIntExact(db.db().query("SELECT COUNT(*) AS n FROM " + table
                + " WHERE code = ?", code).one(Row.class).map(r -> r.asLong("n")).orElse(0L));
    }

    private static final class EastMoneyStub implements HttpGateway {
        @Override public HttpResponse<String> send(HttpRequest request) {
            return new Response(200, request.uri().toString().contains("RPTA_WEB_RZRQ_GGMX")
                ? """
                  {"result":{"data":[
                    {"DATE":"2026-12-05 00:00:00","SECNAME":"测试","RZYE":100000000,
                     "RZMRE":200000000,"RZCHE":50000000,"RZJME":150000000,
                     "RZJME3D":300000000,"RZJME5D":400000000,"RZJME10D":500000000,
                     "RZYEZB":1.23,"RQYE":10000000,"RQYL":1000,"RQMCL":20000000},
                    {"DATE":"2026-12-04 00:00:00","SECNAME":"测试","RZYE":90000000}
                  ]}}
                  """
                : """
                  {"result":{"data":[
                    {"TRADE_DATE":"2026-12-05","PE_TTM":20.5,"PB_MRQ":3.2,"PS_TTM":8.1,
                     "PCF_OCF_TTM":15.0,"TOTAL_MARKET_CAP":2500000000000},
                    {"TRADE_DATE":"2026-12-04","PE_TTM":20.0,"PB_MRQ":3.1}
                  ]}}
                  """);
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

    private static final class NoopWrite implements KlineWritePort {
        @Override public int upsert(List<? extends KLineBar> bars, String code, Market market,
                                    KlinePeriod period) { return 0; }
        @Override public int upsertIndex(List<? extends KLineBar> bars, String code, Market market,
                                         KlinePeriod period) { return 0; }
    }

    private static final class TwoCodeCatalog implements StockCatalogPort {
        @Override public void ensureLoaded() { }
        @Override public StockInfo getCore(StockIdentity stock) {
            return StockInfo.fromIdentity(stock, "");
        }
        @Override public StockIdentity getIdentity(String code) {
            return CODES.contains(code) ? StockIdentity.of(code, Market.CN) : null;
        }
        @Override public List<StockIdentity> search(String query, int limit) { return List.of(); }
        @Override public int size() { return CODES.size(); }
        @Override public List<StockIdentity> allCn() {
            return CODES.stream().map(c -> StockIdentity.of(c, Market.CN)).toList();
        }
        @Override public List<String> allCnCodes() { return CODES; }
    }
}
