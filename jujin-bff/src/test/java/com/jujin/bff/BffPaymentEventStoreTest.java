package com.jujin.bff;

import com.jujin.bff.port.BffPaymentEventPort;
import com.jujin.bff.storage.postgres.BffPostgresPaymentEventStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class BffPaymentEventStoreTest {

    @BeforeEach
    void pg() throws Exception {
        BffTestPg.assume();
        BffTestPg.clean();
    }

    @Test
    void eventClaimIsIdempotentAndReleaseAllowsRetry() throws Exception {
        var store = new BffPostgresPaymentEventStore(BffTestPg.pg());

        assertEquals(BffPaymentEventPort.Claim.NEW,
            store.claim("wechat", "refund-event-1", "refund"));
        assertEquals(BffPaymentEventPort.Claim.IN_PROGRESS,
            store.claim("wechat", "refund-event-1", "refund"));

        store.release("wechat", "refund-event-1");
        assertEquals(BffPaymentEventPort.Claim.NEW,
            store.claim("wechat", "refund-event-1", "refund"));

        store.markProcessed("wechat", "refund-event-1");
        assertEquals(BffPaymentEventPort.Claim.PROCESSED,
            store.claim("wechat", "refund-event-1", "refund"));
    }

    @Test
    void purgeOnlyRemovesOldProcessedEvents() throws Exception {
        var store = new BffPostgresPaymentEventStore(BffTestPg.pg());
        store.claim("wechat", "old-processed", "refund");
        store.markProcessed("wechat", "old-processed");
        store.claim("wechat", "new-processed", "refund");
        store.markProcessed("wechat", "new-processed");
        store.claim("wechat", "in-progress", "refund");

        try (var c = BffTestPg.pg().open(); var ps = c.prepareStatement(
            "UPDATE bff_payment_event SET processed_at=? WHERE event_id='old-processed'")) {
            ps.setTimestamp(1, java.sql.Timestamp.from(
                java.time.Instant.now().minus(java.time.Duration.ofDays(120))));
            ps.executeUpdate();
        }
        int purged = store.purgeProcessedBefore(
            java.time.Instant.now().minus(java.time.Duration.ofDays(90)));
        assertEquals(1, purged);
        assertEquals(BffPaymentEventPort.Claim.PROCESSED,
            store.claim("wechat", "new-processed", "refund"));
        assertEquals(BffPaymentEventPort.Claim.IN_PROGRESS,
            store.claim("wechat", "in-progress", "refund"));
        assertEquals(BffPaymentEventPort.Claim.NEW,
            store.claim("wechat", "old-processed", "refund"), "清理后可重新 claim");
    }
}
