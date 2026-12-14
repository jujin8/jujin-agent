package com.jujin.bff;

import com.jujin.bff.port.BffPaymentEventPort;
import com.jujin.bff.storage.postgres.BffPostgres;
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
    void staleClaimCanBeTakenOverAfterTtlAndPurged() throws Exception {
        var pg = BffTestPg.pg();
        var store = new BffPostgresPaymentEventStore(pg);

        assertEquals(BffPaymentEventPort.Claim.NEW, store.claim("wechat", "crash-claim", "refund"));
        assertEquals(BffPaymentEventPort.Claim.IN_PROGRESS,
            store.claim("wechat", "crash-claim", "refund"));

        // 模拟“claim 后进程崩溃”：received_at 拨到 6 分钟前（TTL=5 分钟）。
        ageClaim(pg, "crash-claim", java.time.Duration.ofMinutes(6));
        assertEquals(BffPaymentEventPort.Claim.NEW,
            store.claim("wechat", "crash-claim", "refund"), "超过 TTL 应允许接管");

        // 再放旧一次，验证兜底清理；清理后可重新 claim。
        ageClaim(pg, "crash-claim", java.time.Duration.ofMinutes(6));
        int purged = store.purgeStaleClaimsBefore(java.time.Instant.now());
        assertEquals(1, purged);
        assertEquals(BffPaymentEventPort.Claim.NEW,
            store.claim("wechat", "crash-claim", "refund"));
    }

    private static void ageClaim(BffPostgres pg, String eventId, java.time.Duration age)
            throws Exception {
        try (var c = pg.open(); var ps = c.prepareStatement(
            "UPDATE bff_payment_event SET received_at=? WHERE event_id=?")) {
            ps.setTimestamp(1, java.sql.Timestamp.from(java.time.Instant.now().minus(age)));
            ps.setString(2, eventId);
            ps.executeUpdate();
        }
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
