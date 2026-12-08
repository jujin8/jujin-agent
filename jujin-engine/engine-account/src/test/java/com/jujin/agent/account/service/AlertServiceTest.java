package com.jujin.agent.account.service;

import com.jujin.agent.account.port.AlertStorePort;
import com.jujin.agent.account.model.Alert;
import com.jujin.agent.storage.Market;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class AlertServiceTest {

    /** 内存端口：验证的是 AlertService 的账户/触发语义，不是文件布局。 */
    private static final class MemoryAlertStore implements AlertStorePort {
        private final Map<String, List<Alert>> data = new LinkedHashMap<>();

        @Override public List<Alert> load(String accountId) {
            return new ArrayList<>(data.getOrDefault(accountId, List.of()));
        }

        @Override public void save(String accountId, List<Alert> alerts) {
            data.put(accountId, new ArrayList<>(alerts));
        }

        @Override public List<String> accounts() {
            return new ArrayList<>(data.keySet());
        }
    }

    @Test
    void alertsAreIsolatedPerAccount() {
        var service = new AlertService(new MemoryAlertStore());
        service.add("alice", "600519", "贵州茅台", new BigDecimal("1800"), "above");
        service.add("bob", "000001", "平安银行", new BigDecimal("12"), "below");

        assertEquals(1, service.list("alice").size());
        assertEquals("600519", service.list("alice").getFirst().code());
        service.remove("alice", "600519");
        assertTrue(service.list("alice").isEmpty());
        assertEquals(1, service.list("bob").size());
    }

    @Test
    void blankAccountFailsLoudly() {
        var service = new AlertService(new MemoryAlertStore());
        assertThrows(IllegalArgumentException.class, () -> service.list(" "));
        assertThrows(IllegalArgumentException.class,
            () -> service.add(null, "600519", "x", BigDecimal.TEN, "above"));
    }

    @Test
    void triggersAboveAndBelowOnlyOnce() {
        var service = new AlertService(new MemoryAlertStore());
        service.add("local", "600519", "茅台", new BigDecimal("1800"), "above");
        service.add("local", "000001", "平安", new BigDecimal("12"), "below");

        var fired = service.check(code -> "600519".equals(code)
            ? new BigDecimal("1802.5") : new BigDecimal("11.8"));
        assertEquals(2, fired.size());
        assertEquals("local", fired.getFirst().accountId());
        assertTrue(service.list("local").stream().allMatch(Alert::triggered));
        assertTrue(service.check(code -> new BigDecimal("9999")).isEmpty(),
            "已触发的不再重复");
    }

    @Test
    void quoteErrorsDoNotAbortOtherAccounts() {
        var service = new AlertService(new MemoryAlertStore());
        service.add("a", "600519", "茅台", BigDecimal.TEN, "above");
        service.add("b", "000001", "平安", BigDecimal.TEN, "above");

        var fired = service.check(code -> {
            if ("600519".equals(code)) throw new IllegalStateException("quote down");
            return BigDecimal.valueOf(20);
        });
        assertEquals(1, fired.size());
        assertEquals("b", fired.getFirst().accountId());
    }

    @Test
    void alertJsonRoundTripsV1AndLegacyArray() {
        var alerts = List.of(new Alert("600519", "茅台", new BigDecimal("1800"),
            "above", true));
        var json = AlertJson.toJson(alerts);
        var parsed = AlertJson.fromJson(json);
        assertEquals(alerts.getFirst().code(), parsed.getFirst().code());
        assertTrue(parsed.getFirst().triggered());

        var legacy = AlertJson.fromJson("""
            [{"code":"000001","name":"平安","target":"12","direction":"below"}]
            """);
        assertEquals("000001", legacy.getFirst().code());
        assertFalse(legacy.getFirst().triggered());
        assertTrue(AlertJson.fromJson("not json").isEmpty());
    }

    @Test
    void defaultsCoverAllMarketsWithTenCodes() {
        for (var market : Market.values()) {
            assertEquals(10, WatchlistDefaults.defaultWatchlist(market).size(), market.name());
        }
    }
}
