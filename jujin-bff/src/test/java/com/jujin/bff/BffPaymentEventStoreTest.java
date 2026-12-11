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
}
