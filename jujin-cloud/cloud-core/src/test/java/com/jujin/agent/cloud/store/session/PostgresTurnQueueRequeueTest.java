package com.jujin.agent.cloud.store.session;

import com.jujin.agent.cloud.PostgresTestSupport;
import com.jujin.agent.cloud.store.CloudDatabase;
import com.jujin.agent.harness.loop.TurnQueue;
import com.jujin.freeway.commons.coercion.CoercerDefault;
import com.jujin.freeway.ioc.symbol.SymbolProvider;
import com.jujin.freeway.ioc.symbol.SymbolSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class PostgresTurnQueueRequeueTest {
    private CloudDatabase db;
    private PostgresTurnQueueBackend backend;

    @BeforeEach void setUp() {
        PostgresTestSupport.configure();
        db = new CloudDatabase(SymbolSource.of(new CoercerDefault(), SymbolProvider.systemProperties()));
        backend = new PostgresTurnQueueBackend(db);
    }
    @AfterEach void tearDown() {
        if (db != null) db.close();
        PostgresTestSupport.clear();
    }

    @Test
    void failedClaimCanBeRequeuedEvenWhenNewOffersFillTheFreedSlot() {
        var key = com.jujin.agent.runtime.session.SessionKey.of("local", "requeue-reservation");
        backend.clear(key);
        var queue = new TurnQueue(backend);
        for (int i = 0; i < TurnQueue.MAX_PER_SESSION; i++) {
            assertTrue(queue.offer(new TurnQueue.Item("local", "requeue-reservation", "old-" + i, false)) > 0);
        }
        var claim = queue.claim(key);
        assertNotNull(claim);
        assertTrue(queue.offer(new TurnQueue.Item("local", "requeue-reservation", "new-arrival", false)) > 0);
        assertTrue(queue.settle(claim, false));
        assertEquals(TurnQueue.MAX_PER_SESSION + 1, queue.size(key));
        assertEquals("old-0", queue.peekAll(key).getFirst().message());
        backend.clear(key);
    }
}
