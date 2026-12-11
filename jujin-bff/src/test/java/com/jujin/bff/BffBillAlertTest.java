package com.jujin.bff;

import com.jujin.bff.billing.BffAlertPort;
import com.jujin.bff.billing.BffAlertSettings;
import com.jujin.bff.billing.BffBillAlertService;
import com.jujin.bff.storage.postgres.BffPostgresBillStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class BffBillAlertTest {

    @BeforeEach
    void pg() throws Exception {
        BffTestPg.assume();
        BffTestPg.clean();
    }

    @Test
    void timeoutBillIsAlertedAndMarkedSent() throws Exception {
        var pg = BffTestPg.pg();
        var store = new BffPostgresBillStore(pg);
        var bill = store.create("u", "acct", "s", "t-timeout",
            new BigDecimal("0.25"), "CNY");
        try (var c = pg.open();
             var ps = c.prepareStatement("UPDATE bff_bill SET created_at=? WHERE id=?")) {
            ps.setTimestamp(1, Timestamp.from(Instant.now().minusSeconds(7200)));
            ps.setString(2, bill.id());
            ps.executeUpdate();
        }

        var seen = new AtomicReference<BffAlertPort.BillAlert>();
        BffAlertPort alert = a -> {
            seen.set(a);
            return BffAlertPort.Delivery.sent();
        };
        var service = new BffBillAlertService(store, alert,
            new BffAlertSettings("https://alert.example/hook", "x".repeat(16), 1));

        assertEquals(1, service.reconcileTimeouts());
        assertEquals(1, service.deliverDueAlerts());
        assertNotNull(seen.get());
        assertEquals("t-timeout", seen.get().turnId());
        assertEquals("acct", seen.get().accountId());
        assertTrue(seen.get().waitMinutes() >= 100);

        try (var c = pg.open();
             var ps = c.prepareStatement("SELECT status, alert_status FROM bff_bill WHERE id=?")) {
            ps.setString(1, bill.id());
            try (var rs = ps.executeQuery()) {
                assertTrue(rs.next());
                assertEquals("TIMEOUT", rs.getString("status"));
                assertEquals("SENT", rs.getString("alert_status"));
            }
        }
    }

    @Test
    void unconfiguredAlertIsMarkedDisabledButBillStaysTimeout() throws Exception {
        var pg = BffTestPg.pg();
        var store = new BffPostgresBillStore(pg);
        var bill = store.create("u", "acct", "s", "t-disabled",
            new BigDecimal("0.25"), "CNY");
        try (var c = pg.open();
             var ps = c.prepareStatement("UPDATE bff_bill SET created_at=? WHERE id=?")) {
            ps.setTimestamp(1, Timestamp.from(Instant.now().minusSeconds(7200)));
            ps.setString(2, bill.id());
            ps.executeUpdate();
        }
        var service = new BffBillAlertService(store,
            a -> BffAlertPort.Delivery.skipped("not configured"),
            new BffAlertSettings("", "", 1));

        assertEquals(1, service.reconcileTimeouts());
        assertEquals(0, service.deliverDueAlerts());
        try (var c = pg.open();
             var ps = c.prepareStatement("SELECT status, alert_status FROM bff_bill WHERE id=?")) {
            ps.setString(1, bill.id());
            try (var rs = ps.executeQuery()) {
                assertTrue(rs.next());
                assertEquals("TIMEOUT", rs.getString("status"));
                assertEquals("DISABLED", rs.getString("alert_status"));
            }
        }
    }
}
