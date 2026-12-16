package com.jujin.agent.http.handlers.market;

import com.jujin.agent.account.model.Alert;
import com.jujin.agent.account.port.AlertStorePort;
import com.jujin.agent.account.port.WatchlistPort;
import com.jujin.agent.account.service.AlertService;
import com.jujin.agent.http.handlers.HttpExchangeStub;
import com.jujin.agent.http.support.RequestAccounts;
import com.jujin.agent.runtime.identity.RequestAccount;
import com.jujin.agent.runtime.identity.RequestContext;
import com.jujin.agent.storage.Market;
import com.jujin.freeway.http.HttpExchange;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.*;
import java.util.function.UnaryOperator;

import static org.junit.jupiter.api.Assertions.*;

class MarketHandlersTest {

    private final RequestAccounts accounts = new RequestAccounts(null);

    @Test
    void alertsListAddRemoveUseCurrentAccount() throws Exception {
        var store = new FakeAlerts();
        var service = new AlertService(store);

        var list = HttpExchangeStub.get();
        run(() -> new MarketHandlers.AlertsList(service, accounts).handle(list.exchange()));
        assertEquals(200, list.status());
        assertEquals(List.of(), list.json());

        var add = HttpExchangeStub.of("POST", "/api/alerts", Map.of(
            "code", "600519", "target", "1680.5", "direction", "above"), Map.of(), null);
        run(() -> new MarketHandlers.AlertsAdd(service, accounts).handle(add.exchange()));
        assertEquals(200, add.status());
        assertEquals(1, store.load("local").size());
        assertEquals(new BigDecimal("1680.5"), store.load("local").get(0).targetPrice());

        var remove = HttpExchangeStub.of("DELETE", "/api/alerts", Map.of("code", "600519"),
            Map.of(), null);
        run(() -> new MarketHandlers.AlertsRemove(service, accounts).handle(remove.exchange()));
        assertEquals(200, remove.status());
        assertTrue(store.load("local").isEmpty());
    }

    @Test
    void alertAddRejectsInvalidTargetAndDirection() throws Exception {
        var store = new FakeAlerts();
        var service = new AlertService(store);
        for (var params : List.of(
                Map.of("code", "600519", "target", "not-a-number"),
                Map.of("code", "600519", "target", "0"),
                Map.of("code", "600519", "target", "-1"),
                Map.of("code", "600519", "target", "10", "direction", "up"))) {
            var ex = HttpExchangeStub.of("POST", "/api/alerts", params, Map.of(), null);
            var error = assertThrows(com.jujin.agent.http.support.ApiException.class,
                () -> run(() -> new MarketHandlers.AlertsAdd(service, accounts).handle(ex.exchange())));
            assertEquals(400, error.status(), params.toString());
        }
        assertTrue(store.load("local").isEmpty());
    }

    @Test
    void watchlistGetAndSaveExposeExplicitMarket() throws Exception {
        var watchlist = new FakeWatchlist();
        watchlist.save("local", Market.CN, Set.of("600519"));

        var get = HttpExchangeStub.of("GET", "/api/watchlist/CN", Map.of(),
            Map.of("market", "CN"), null);
        run(() -> new MarketHandlers.WatchlistGet(watchlist, accounts).handle(get.exchange()));
        assertEquals(200, get.status());
        var body = assertInstanceOf(com.jujin.agent.http.dto.MarketViews.WatchlistView.class,
            get.json());
        assertEquals("CN", body.market());
        assertTrue(body.stocks().contains("600519"));

        var save = HttpExchangeStub.of("POST", "/api/watchlist/CN",
            Map.of("stocks", "600519,000858"), Map.of("market", "CN"), null);
        run(() -> new MarketHandlers.WatchlistSave(watchlist, accounts).handle(save.exchange()));
        assertEquals(200, save.status());
        assertEquals(Set.of("600519", "000858"), watchlist.load("local", Market.CN));
    }

    private void run(ThrowingRunnable action) throws Exception {
        RequestContext.call(RequestAccount.local("local"), () -> {
            action.run();
            return null;
        });
    }

    @FunctionalInterface
    private interface ThrowingRunnable {
        void run() throws Exception;
    }

    private static final class FakeAlerts implements AlertStorePort {
        private final Map<String, List<Alert>> data = new HashMap<>();

        @Override public List<Alert> load(String accountId) {
            return new ArrayList<>(data.getOrDefault(accountId, List.of()));
        }
        @Override public void save(String accountId, List<Alert> alerts) {
            data.put(accountId, new ArrayList<>(alerts));
        }
        @Override public List<String> accounts() { return List.copyOf(data.keySet()); }
    }

    private static final class FakeWatchlist implements WatchlistPort {
        private final Map<String, Set<String>> data = new HashMap<>();

        @Override public Set<String> load(String accountId, Market market) {
            return new LinkedHashSet<>(data.getOrDefault(key(accountId, market), Set.of()));
        }
        @Override public Set<String> update(String accountId, Market market,
                                            UnaryOperator<Set<String>> mutate) {
            var next = mutate.apply(load(accountId, market));
            save(accountId, market, next);
            return next;
        }
        @Override public void save(String accountId, Market market, Set<String> stocks) {
            data.put(key(accountId, market), new LinkedHashSet<>(stocks));
        }
        private static String key(String accountId, Market market) {
            return accountId + ":" + market;
        }
    }
}
