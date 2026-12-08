package com.jujin.agent.cloud.adapter.archive;

import com.jujin.agent.cloud.PostgresTestSupport;

import com.jujin.agent.cloud.adapter.archive.CloudSessionArchiver;


import com.jujin.agent.cloud.store.CloudDatabase;
import com.jujin.agent.cloud.store.session.PostgresSessionStore;
import com.jujin.freeway.commons.coercion.CoercerDefault;
import com.jujin.freeway.ioc.symbol.SymbolProvider;
import com.jujin.freeway.ioc.symbol.SymbolSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class CloudSessionArchiverTest {

    private CloudDatabase db;
    private PostgresSessionStore store;

    @BeforeEach
    void setUp() {
        PostgresTestSupport.configure();
        db = new CloudDatabase(SymbolSource.of(new CoercerDefault(),
            SymbolProvider.systemProperties()));
        store = new PostgresSessionStore(db);
    }

    @AfterEach
    void tearDown() {
        if (db != null) db.close();
        PostgresTestSupport.clear();
    }

    @Test
    void runExposesLastRunEvenWhenNothingIsArchived() {
        var archiver = new CloudSessionArchiver(store, 1, 1);
        archiver.runArchiveAsLeader();
        assertNotNull(archiver.lastRunAt());
        assertEquals(0, archiver.lastArchived());
        assertNull(archiver.lastError());
    }
}
