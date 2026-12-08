package com.jujin.agent.cloud.store.market;

import com.jujin.agent.cloud.store.CloudDatabase;

import com.jujin.agent.cloud.PostgresTestSupport;
import com.jujin.freeway.commons.coercion.CoercerDefault;
import com.jujin.freeway.ioc.symbol.SymbolProvider;
import com.jujin.freeway.ioc.symbol.SymbolSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class CloudDataVersionStatusTest {

    private CloudDatabase db;
    private CloudDataVersionStore versions;

    @BeforeEach
    void setUp() {
        PostgresTestSupport.configure();
        db = new CloudDatabase(SymbolSource.of(new CoercerDefault(),
            SymbolProvider.systemProperties()));
        versions = new CloudDataVersionStore(db);
    }

    @AfterEach
    void tearDown() {
        if (db != null) db.close();
        PostgresTestSupport.clear();
    }

    @Test
    void emptyDatasetIsSkippedNotFailedAndHasNoActiveVersion() {
        long ingest = versions.begin("quote.empty", "test:empty", null);
        versions.skipped(ingest, "source table empty");
        var row = db.db().query("SELECT status, error FROM cloud_data_ingest WHERE ingest_id = ?",
                ingest).one(com.jujin.freeway.db.Row.class).orElseThrow();
        assertEquals("SKIPPED", row.asString("status"));
        assertTrue(row.asString("error").contains("empty"));
        assertTrue(versions.active("quote.empty").isEmpty());
    }

    @Test
    void activePointerMustReferenceAnExistingIngest() {
        assertThrows(RuntimeException.class, () ->
            versions.promote("quote.invalid", 9_999_999_999L, "bad"));
    }
}
