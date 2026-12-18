package com.jujin.agent.abilities.support.dataops;

import com.jujin.agent.storage.MarketTime;

import com.jujin.agent.market.port.StockCatalogPort;
import com.jujin.agent.market.source.MarketDataRefreshService;
import com.jujin.agent.market.port.EventBackfillPort;
import com.jujin.agent.market.port.MarketCollectionPort;
import com.jujin.agent.market.port.FundamentalsRefreshPort;
import com.jujin.agent.runtime.core.ToolStatus;
import com.jujin.agent.storage.StockIdentity;
import com.jujin.agent.storage.StockInfo;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class DataRefreshServiceKindsTest {

    @Test
    void fundamentalRefreshesRequestedCodes() {
        var fundamentals = new FakeFundamentals();
        var service = service(fundamentals, new FakeEvents(), new FakeSnapshots(),
            new FakeCatalog(List.of("600519", "000001")));

        var result = service.refreshResult("fundamental", List.of("600519"), 0);

        assertEquals(ToolStatus.OK, result.status());
        assertEquals(List.of("600519"), fundamentals.seen);
        assertEquals(1, result.succeeded());
    }

    @Test
    void fundamentalWithoutCodesUsesCatalog() {
        var fundamentals = new FakeFundamentals();
        var service = service(fundamentals, new FakeEvents(), new FakeSnapshots(),
            new FakeCatalog(List.of("600519", "000001")));

        var result = service.refreshResult("fundamental", List.of(), 0);

        assertEquals(ToolStatus.OK, result.status());
        assertEquals(List.of("600519", "000001"), fundamentals.seen);
    }

    @Test
    void eventStartsBackgroundBackfillAndRejectsCodes() {
        var events = new FakeEvents();
        var service = service(new FakeFundamentals(), events, new FakeSnapshots(),
            new FakeCatalog(List.of()));

        var withCodes = service.refreshResult("event", List.of("600519"), 0);
        assertEquals(ToolStatus.FAILED, withCodes.status());
        assertNull(events.started);

        var started = service.refreshResult("event", List.of(), 5);
        assertEquals(ToolStatus.OK, started.status());
        assertNotNull(events.started);
        assertEquals(MarketTime.today().minusDays(5), events.started.from());
        assertTrue(started.text().contains("后台"));
    }

    @Test
    void snapshotRefreshesAllMarketAndRejectsCodes() {
        var snapshots = new FakeSnapshots();
        var service = service(new FakeFundamentals(), new FakeEvents(), snapshots,
            new FakeCatalog(List.of()));

        var withCodes = service.refreshResult("snapshot", List.of("600519"), 0);
        assertEquals(ToolStatus.FAILED, withCodes.status());

        var result = service.refreshResult("snapshot", List.of(), 0);
        assertEquals(ToolStatus.OK, result.status());
        assertEquals(11, snapshots.sectors);
        assertEquals(22, snapshots.margin);
        assertEquals(33, snapshots.valuation);
        assertTrue(result.text().contains("板块: 11 条"));
    }

    private static DataRefreshService service(FundamentalsRefreshPort fundamentals,
                                              EventBackfillPort events,
                                              MarketCollectionPort snapshots,
                                              StockCatalogPort catalog) {
        return new DataRefreshService(
            new MarketDataRefreshService(null, fundamentals, events, snapshots, catalog), null);
    }

    private static final class FakeFundamentals implements FundamentalsRefreshPort {
        List<String> seen = List.of();

        @Override public void ensureFresh(String code) { }

        @Override public int refreshAll(Collection<String> codes) {
            seen = new ArrayList<>(codes);
            return codes.size();
        }
    }

    private static final class FakeEvents implements EventBackfillPort {
        Options started;

        @Override public Progress status() {
            return new Progress(false, "idle", 0, "尚未运行", null, null, 0, 0, null);
        }

        @Override public Progress start(Options options) {
            started = options;
            return new Progress(true, "starting", 0, "准备开始", options.from(), options.to(),
                0, 0, "now");
        }
    }

    private static final class FakeSnapshots implements MarketCollectionPort {
        int sectors = 11;
        int margin = 22;
        int valuation = 33;

        @Override public int indexes() { return 0; }
        @Override public int staleKlines() { return 0; }
        @Override public int driftedRecollect() { return 0; }
        @Override public int fullRecollect() { return 0; }
        @Override public int consensusStale(int days) { return 0; }
        @Override public int sectors() { return sectors; }
        @Override public int margin() { return margin; }
        @Override public int valuation() { return valuation; }
    }

    private static final class FakeCatalog implements StockCatalogPort {
        private final List<String> codes;

        FakeCatalog(List<String> codes) { this.codes = codes; }

        @Override public void ensureLoaded() { }
        @Override public StockInfo getCore(StockIdentity stock) { return null; }
        @Override public StockIdentity getIdentity(String code) { return null; }
        @Override public List<StockIdentity> search(String query, int limit) { return List.of(); }
        @Override public int size() { return codes.size(); }
        @Override public List<StockIdentity> allCn() { return List.of(); }
        @Override public List<String> allCnCodes() { return codes; }
    }
}
