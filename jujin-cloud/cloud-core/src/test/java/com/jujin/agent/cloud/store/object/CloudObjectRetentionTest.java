package com.jujin.agent.cloud.store.object;

import com.jujin.agent.cloud.store.CloudDatabase;

import com.jujin.agent.cloud.PostgresTestSupport;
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

class CloudObjectRetentionTest {

    private CloudDatabase db;
    private PostgresObjectStorage objects;

    @BeforeEach
    void setUp() {
        PostgresTestSupport.configure();
        db = new CloudDatabase(SymbolSource.of(new CoercerDefault(),
            SymbolProvider.systemProperties()));
        objects = new PostgresObjectStorage(db);
    }

    @AfterEach
    void tearDown() {
        if (db != null) db.close();
        PostgresTestSupport.clear();
    }

    @Test
    void archivesLiveObjectThenPurgesArchiveAndCanRestore() throws Exception {
        String bucket = "ret-" + UUID.randomUUID();
        String key = "old.txt";
        byte[] data = "hello".getBytes(StandardCharsets.UTF_8);
        insertOld(bucket, key, data, 10);

        var retention = new CloudObjectRetention(db);
        var archived = retention.archiveAndPurge(1, 365, 10_000, false);
        assertTrue(archived.archived() >= 1);
        assertTrue(objects.get(bucket, key).isEmpty());
        assertEquals(1, count("SELECT COUNT(*) AS n FROM cloud_object_archive "
            + "WHERE bucket = ? AND object_key = ?", bucket, key));

        // 让归档超过保留期，下一轮清理删除它。
        db.db().execute("UPDATE cloud_object_archive SET archived_at = ? "
                + "WHERE bucket = ? AND object_key = ?",
            Timestamp.from(Instant.now().minus(400, ChronoUnit.DAYS)), bucket, key);
        var purged = retention.archiveAndPurge(1, 365, 10_000, false);
        assertTrue(purged.purged() >= 1);
        assertEquals(0, count("SELECT COUNT(*) AS n FROM cloud_object_archive "
            + "WHERE bucket = ? AND object_key = ?", bucket, key));

        // 再建一个对象，归档后可恢复。
        insertOld(bucket, key, data, 10);
        retention.archiveAndPurge(1, 365, 10_000, false);
        assertTrue(retention.restore(bucket, key));
        assertArrayEquals(data, objects.get(bucket, key).orElseThrow());
    }

    @Test
    void oversizedObjectsStayLiveAndCannotBeRestored() throws Exception {
        String bucket = "ret-big-" + UUID.randomUUID();
        String key = "big.bin";
        byte[] data = new byte[8];
        insertOld(bucket, key, data, 10);
        var retention = new CloudObjectRetention(db, 4);
        var report = retention.archiveAndPurge(1, 365, 10_000, false);
        assertTrue(report.oversized() >= 1);
        assertArrayEquals(data, objects.get(bucket, key).orElseThrow());
        assertEquals(0, count("SELECT COUNT(*) AS n FROM cloud_object_archive "
            + "WHERE bucket = ? AND object_key = ?", bucket, key));

        db.db().execute("INSERT INTO cloud_object_archive(bucket, object_key, content, "
                + "content_type, size_bytes, updated_at, archived_at) "
                + "VALUES (?, 'archived.bin', ?, 'application/octet-stream', 8, ?, ?)",
            bucket, data, Timestamp.from(Instant.now().minus(10, ChronoUnit.DAYS)),
            Timestamp.from(Instant.now()));
        assertThrows(IllegalStateException.class,
            () -> retention.restore(bucket, "archived.bin"));
        assertTrue(objects.get(bucket, "archived.bin").isEmpty());
    }

    @Test
    void dryRunDoesNotMoveObjects() throws Exception {
        String bucket = "ret-dry-" + UUID.randomUUID();
        String key = "old.txt";
        byte[] data = "kept".getBytes(StandardCharsets.UTF_8);
        insertOld(bucket, key, data, 10);

        var report = new CloudObjectRetention(db).archiveAndPurge(1, 365, 10_000, true);
        assertTrue(report.archived() >= 1);
        assertArrayEquals(data, objects.get(bucket, key).orElseThrow());
    }

    private void insertOld(String bucket, String key, byte[] data, int days) {
        db.db().execute("INSERT INTO cloud_object(bucket, object_key, content, content_type, "
                + "size_bytes, updated_at) VALUES (?, ?, ?, ?, ?, ?)",
            bucket, key, data, "text/plain", data.length,
            Timestamp.from(Instant.now().minus(days, ChronoUnit.DAYS)));
    }

    private int count(String sql, Object... args) {
        return db.db().query(sql, args).one(com.jujin.freeway.db.Row.class)
            .map(r -> r.asInt("n")).orElse(0);
    }
}
