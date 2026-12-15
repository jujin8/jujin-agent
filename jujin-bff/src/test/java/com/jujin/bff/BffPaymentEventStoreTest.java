package com.jujin.bff;

import com.jujin.bff.port.BffPaymentEventPort;
import com.jujin.bff.port.BffPaymentEventPort.ClaimResult;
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

    private static ClaimResult claim(BffPostgresPaymentEventStore store, String eventId) {
        return store.claim("wechat", eventId, "refund");
    }

    @Test
    void eventClaimIsIdempotentAndReleaseAllowsRetry() throws Exception {
        var store = new BffPostgresPaymentEventStore(BffTestPg.pg());

        var first = claim(store, "refund-event-1");
        assertEquals(BffPaymentEventPort.Claim.NEW, first.claim());
        assertNotNull(first.token());
        assertEquals(BffPaymentEventPort.Claim.IN_PROGRESS, claim(store, "refund-event-1").claim());

        store.release("wechat", "refund-event-1", first.token());
        assertEquals(BffPaymentEventPort.Claim.NEW, claim(store, "refund-event-1").claim());

        store.markProcessed("wechat", "refund-event-1");
        assertEquals(BffPaymentEventPort.Claim.PROCESSED, claim(store, "refund-event-1").claim());
    }

    @Test
    void staleClaimCanBeTakenOverAfterTtlAndPurged() throws Exception {
        var pg = BffTestPg.pg();
        var store = new BffPostgresPaymentEventStore(pg);

        assertEquals(BffPaymentEventPort.Claim.NEW, claim(store, "crash-claim").claim());
        assertEquals(BffPaymentEventPort.Claim.IN_PROGRESS, claim(store, "crash-claim").claim());

        // 模拟“claim 后进程崩溃”：received_at 拨到 6 分钟前（TTL=5 分钟）。
        ageClaim(pg, "crash-claim", java.time.Duration.ofMinutes(6));
        assertEquals(BffPaymentEventPort.Claim.NEW,
            claim(store, "crash-claim").claim(), "超过 TTL 应允许接管");

        // 再放旧一次，验证兜底清理；清理后可重新 claim。
        ageClaim(pg, "crash-claim", java.time.Duration.ofMinutes(6));
        int purged = store.purgeStaleClaimsBefore(java.time.Instant.now());
        assertEquals(1, purged);
        assertEquals(BffPaymentEventPort.Claim.NEW, claim(store, "crash-claim").claim());
    }

    @Test
    void staleClaimReleaseCannotDeleteNewClaimAfterTakeover() throws Exception {
        var pg = BffTestPg.pg();
        var store = new BffPostgresPaymentEventStore(pg);

        var old = claim(store, "takeover-claim");
        assertEquals(BffPaymentEventPort.Claim.NEW, old.claim());
        ageClaim(pg, "takeover-claim", java.time.Duration.ofMinutes(6));
        var takeover = claim(store, "takeover-claim");
        assertEquals(BffPaymentEventPort.Claim.NEW, takeover.claim());
        assertNotEquals(old.token(), takeover.token());

        // 旧请求失败调用 release：token 已过期，不能删掉新请求的 CLAIMED。
        store.release("wechat", "takeover-claim", old.token());
        assertEquals(BffPaymentEventPort.Claim.IN_PROGRESS, claim(store, "takeover-claim").claim(),
            "旧 token 的 release 不得释放新 claim");

        // 新请求释放自己的 token 才允许渠道重试重新 claim。
        store.release("wechat", "takeover-claim", takeover.token());
        assertEquals(BffPaymentEventPort.Claim.NEW, claim(store, "takeover-claim").claim());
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
        claim(store, "old-processed");
        store.markProcessed("wechat", "old-processed");
        claim(store, "new-processed");
        store.markProcessed("wechat", "new-processed");
        claim(store, "in-progress");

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
            claim(store, "new-processed").claim());
        assertEquals(BffPaymentEventPort.Claim.IN_PROGRESS,
            claim(store, "in-progress").claim());
        assertEquals(BffPaymentEventPort.Claim.NEW,
            claim(store, "old-processed").claim(), "清理后可重新 claim");
    }
}
