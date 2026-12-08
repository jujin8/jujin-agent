package com.jujin.agent.cloud.adapter.archive;

import com.jujin.agent.cloud.PostgresTestSupport;

import com.jujin.agent.cloud.adapter.archive.CloudObjectArchiver;


import com.jujin.agent.cloud.store.CloudDatabase;
import com.jujin.agent.cloud.store.object.CloudObjectStorage;
import com.jujin.freeway.commons.coercion.CoercerDefault;
import com.jujin.freeway.ioc.symbol.SymbolProvider;
import com.jujin.freeway.ioc.symbol.SymbolSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class CloudObjectArchiverTest {

    private CloudDatabase db;
    private CloudObjectStorage objects;

    @BeforeEach
    void setUp() {
        PostgresTestSupport.configure();
        var symbols = SymbolSource.of(new CoercerDefault(), SymbolProvider.systemProperties());
        db = new CloudDatabase(symbols);
        objects = new CloudObjectStorage(db, symbols);
    }

    @AfterEach
    void tearDown() {
        if (db != null) db.close();
        PostgresTestSupport.clear();
    }

    @Test
    void runOnceArchivesOldObjectAndExposesLastReport() throws Exception {
        String bucket = "archiver-" + UUID.randomUUID();
        byte[] data = "old report".getBytes(StandardCharsets.UTF_8);
        objects.put(bucket, "old.md", data, "text/markdown");
        db.db().execute("UPDATE cloud_object SET updated_at = ? WHERE bucket = ? AND object_key = ?",
            Timestamp.from(Instant.now().minus(10, ChronoUnit.DAYS)), bucket, "old.md");

        var archiver = new CloudObjectArchiver(db, objects, true, 1, 30, 100, 1);
        archiver.runOnce();

        assertTrue(objects.get(bucket, "old.md").isEmpty());
        var count = db.db().query("SELECT COUNT(*) AS n FROM cloud_object_archive "
                + "WHERE bucket = ? AND object_key = 'old.md'", bucket)
            .one(com.jujin.freeway.db.Row.class).orElseThrow().asInt("n");
        assertEquals(1, count);
        assertNotNull(archiver.lastRunAt());
        assertNotNull(archiver.lastReport());
        assertEquals(1, archiver.lastReport().archived());
    }

    @Test
    void liveObjectsWithinRetentionAreUntouched() throws Exception {
        String bucket = "archiver-live-" + UUID.randomUUID();
        objects.put(bucket, "new.md", "new".getBytes(StandardCharsets.UTF_8), "text/markdown");
        var archiver = new CloudObjectArchiver(db, objects, true, 1, 30, 100, 1);
        archiver.runOnce();
        assertTrue(objects.get(bucket, "new.md").isPresent());
    }
}
