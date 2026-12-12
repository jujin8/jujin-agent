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

class PostgresTurnQueueBackendTest {
    private CloudDatabase db;
    private PostgresTurnQueueBackend backend;

    @BeforeEach
    void setUp() {
        PostgresTestSupport.configure();
        db = new CloudDatabase(SymbolSource.of(new CoercerDefault(),
            SymbolProvider.systemProperties()));
        backend = new PostgresTurnQueueBackend(db);
    }

    @AfterEach
    void tearDown() {
        if (db != null) db.close();
        PostgresTestSupport.clear();
    }

    @Test
    void failedOfferDoesNotConsumeDurableQueueCapacity() {
        var key = com.jujin.agent.runtime.session.SessionKey.of("local", "atomic-offer");
        backend.clear(key);
        var invalid = new TurnQueue.Item("local", "atomic-offer", null, false);
        assertThrows(RuntimeException.class, () -> backend.offer(invalid));

        for (int i = 0; i < TurnQueue.MAX_PER_SESSION; i++) {
            assertTrue(backend.offer(new TurnQueue.Item("local", "atomic-offer",
                "message-" + i, false)) > 0);
        }
        assertEquals(TurnQueue.MAX_PER_SESSION, backend.size(key));
        assertEquals(-1, backend.offer(new TurnQueue.Item("local", "atomic-offer",
            "overflow", false)));
        backend.clear(key);
    }

    @Test
    void failedOfferFrontDoesNotConsumeDurableQueueCapacity() {
        var key = com.jujin.agent.runtime.session.SessionKey.of("local", "atomic-front");
        backend.clear(key);
        var invalid = new TurnQueue.Item("local", "atomic-front", null, false);
        assertThrows(RuntimeException.class, () -> backend.offerFront(invalid));

        for (int i = 0; i < TurnQueue.MAX_PER_SESSION; i++) {
            assertTrue(backend.offer(new TurnQueue.Item("local", "atomic-front",
                "message-" + i, false)) > 0);
        }
        assertEquals(TurnQueue.MAX_PER_SESSION, backend.size(key));
        backend.clear(key);
    }
}
