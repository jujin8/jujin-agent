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
        var resumed = claim(store, "refund-event-1");
        assertEquals(BffPaymentEventPort.Claim.NEW, resumed.claim());

        assertTrue(store.markProcessed("wechat", "refund-event-1", resumed.token()));
        assertEquals(BffPaymentEventPort.Claim.PROCESSED, claim(store, "refund-event-1").claim());
        assertFalse(store.markProcessed("wechat", "refund-event-1", resumed.token()),
            "已处理事件不能再次被标记");
    }

    @Test
    void staleCallerTokenCannotMarkNewClaimProcessed() throws Exception {
        var pg = BffTestPg.pg();
        var store = new BffPostgresPaymentEventStore(pg);

        var old = claim(store, "takeover-mark");
        assertEquals(BffPaymentEventPort.Claim.NEW, old.claim());
        ageClaim(pg, "takeover-mark", java.time.Duration.ofMinutes(6));
        var takeover = claim(store, "takeover-mark");
        assertEquals(BffPaymentEventPort.Claim.NEW, takeover.claim());
        assertNotEquals(old.token(), takeover.token());

        assertFalse(store.markProcessed("wechat", "takeover-mark", old.token()),
            "旧 token 不得把新请求的 CLAIMED 覆盖成 PROCESSED");
        assertEquals(BffPaymentEventPort.Claim.IN_PROGRESS,
            claim(store, "takeover-mark").claim(), "新 claim 必须保持处理中");
        assertFalse(store.markProcessed("wechat", "takeover-mark", null));
        assertFalse(store.markProcessed("wechat", "takeover-mark", " "));

        assertTrue(store.markProcessed("wechat", "takeover-mark", takeover.token()));
        assertEquals(BffPaymentEventPort.Claim.PROCESSED,
            claim(store, "takeover-mark").claim());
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
    void archiveOnlyMovesOldProcessedEventsAndKeepsPermanentDedup() throws Exception {
        var pg = BffTestPg.pg();
        var store = new BffPostgresPaymentEventStore(pg);
        var oldProcessed = claim(store, "old-processed");
        assertTrue(store.markProcessed("wechat", "old-processed", oldProcessed.token()));
        var newProcessed = claim(store, "new-processed");
        assertTrue(store.markProcessed("wechat", "new-processed", newProcessed.token()));
        claim(store, "in-progress");

        try (var c = pg.open(); var ps = c.prepareStatement(
            "UPDATE bff_payment_event SET processed_at=? WHERE event_id='old-processed'")) {
            ps.setTimestamp(1, java.sql.Timestamp.from(
                java.time.Instant.now().minus(java.time.Duration.ofDays(120))));
            ps.executeUpdate();
        }
        int archived = store.archiveProcessedBefore(
            java.time.Instant.now().minus(java.time.Duration.ofDays(90)));
        assertEquals(1, archived);
        assertEquals(1, count(pg, "bff_payment_event_archive", "old-processed"));
        assertEquals(0, count(pg, "bff_payment_event", "old-processed"),
            "归档后运行账本不再保留旧行");
        assertEquals(BffPaymentEventPort.Claim.PROCESSED,
            claim(store, "new-processed").claim());
        assertEquals(BffPaymentEventPort.Claim.IN_PROGRESS,
            claim(store, "in-progress").claim());
        assertEquals(BffPaymentEventPort.Claim.PROCESSED,
            claim(store, "old-processed").claim(), "归档后极晚重试仍按已处理返回");
        assertEquals(0, count(pg, "bff_payment_event", "old-processed"),
            "归档事件 claim 不得在运行账本留下 CLAIMED 行");
        assertEquals(0, store.archiveProcessedBefore(
                java.time.Instant.now().minus(java.time.Duration.ofDays(90))),
            "已归档事件不重复计数");
    }

    @Test
    void archivedEventClaimReturnsProcessedAndCleansAnyInsertedClaim() throws Exception {
        var pg = BffTestPg.pg();
        var store = new BffPostgresPaymentEventStore(pg);
        try (var c = pg.open(); var ps = c.prepareStatement(
            "INSERT INTO bff_payment_event_archive(provider,event_id,event_type,processed_at) " +
                "VALUES (?,?,?,now())")) {
            ps.setString(1, "wechat");
            ps.setString(2, "archived-only");
            ps.setString(3, "refund");
            ps.executeUpdate();
        }

        assertEquals(BffPaymentEventPort.Claim.PROCESSED,
            claim(store, "archived-only").claim());
        assertEquals(0, count(pg, "bff_payment_event", "archived-only"),
            "命中归档不得在主表留下 CLAIMED 行");
        assertEquals(1, count(pg, "bff_payment_event_archive", "archived-only"));
    }

    @Test
    void archiveMoveIsIdempotentWhenArchiveRowAlreadyExists() throws Exception {
        var pg = BffTestPg.pg();
        var store = new BffPostgresPaymentEventStore(pg);
        try (var c = pg.open(); var ps = c.prepareStatement(
            "INSERT INTO bff_payment_event_archive(provider,event_id,event_type,processed_at) " +
                "VALUES (?,?,?,now())")) {
            ps.setString(1, "wechat");
            ps.setString(2, "already-archived");
            ps.setString(3, "refund");
            ps.executeUpdate();
        }
        // 模拟历史遗留状态：主表与归档表同时存在同一条 PROCESSED 事件。
        try (var c = pg.open(); var ps = c.prepareStatement(
            "INSERT INTO bff_payment_event(provider,event_id,event_type,status,received_at," +
                "processed_at) VALUES (?,?,?,'PROCESSED',now(),?)")) {
            ps.setString(1, "wechat");
            ps.setString(2, "already-archived");
            ps.setString(3, "refund");
            ps.setTimestamp(4, java.sql.Timestamp.from(
                java.time.Instant.now().minus(java.time.Duration.ofDays(120))));
            ps.executeUpdate();
        }
        int moved = store.archiveProcessedBefore(
            java.time.Instant.now().minus(java.time.Duration.ofDays(90)));
        assertEquals(1, moved);
        assertEquals(0, count(pg, "bff_payment_event", "already-archived"));
        assertEquals(1, count(pg, "bff_payment_event_archive", "already-archived"),
            "主键冲突时归档保留现有行且不报错");
        assertEquals(BffPaymentEventPort.Claim.PROCESSED,
            claim(store, "already-archived").claim());
    }

    private static int count(BffPostgres pg, String table, String eventId) throws Exception {
        try (var c = pg.open(); var ps = c.prepareStatement(
            "SELECT COUNT(*) FROM " + table + " WHERE event_id=?")) {
            ps.setString(1, eventId);
            try (var rs = ps.executeQuery()) {
                rs.next();
                return rs.getInt(1);
            }
        }
    }
}
