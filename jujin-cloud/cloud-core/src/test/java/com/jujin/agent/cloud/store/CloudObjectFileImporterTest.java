package com.jujin.agent.cloud.store;

import com.jujin.agent.cloud.PostgresTestSupport;
import com.jujin.freeway.commons.coercion.CoercerDefault;
import com.jujin.freeway.ioc.symbol.SymbolProvider;
import com.jujin.freeway.ioc.symbol.SymbolSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class CloudObjectFileImporterTest {

    @TempDir Path root;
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
    void importsFilesIdempotentlyAndRespectsDryRun() throws Exception {
        String bucket = "imp-" + UUID.randomUUID();
        Path file = root.resolve(bucket).resolve("nested/report.json");
        Files.createDirectories(file.getParent());
        byte[] data = "{\"ok\":true}".getBytes(StandardCharsets.UTF_8);
        Files.write(file, data);
        Path meta = root.resolve(".meta").resolve(bucket)
            .resolve("nested/report.json.meta");
        Files.createDirectories(meta.getParent());
        Files.writeString(meta, HexFormat.of().formatHex(
                MessageDigest.getInstance("SHA-256").digest(data))
            + "\t" + data.length + "\tapplication/json\n");

        var importer = new CloudObjectFileImporter(root, objects, false, true, 1024);
        var dry = importer.run();
        assertEquals(1, dry.imported());
        assertTrue(objects.get(bucket, "nested/report.json").isEmpty());

        var imported = new CloudObjectFileImporter(root, objects, false, false, 1024).run();
        assertEquals(1, imported.imported());
        assertEquals(0, imported.failed());
        assertArrayEquals(data, objects.get(bucket, "nested/report.json").orElseThrow());

        var again = new CloudObjectFileImporter(root, objects, false, false, 1024).run();
        assertEquals(1, again.skipped());
        assertEquals(0, again.imported());
    }

    @Test
    void rejectsOversizedOrCorruptFiles() throws Exception {
        String bucket = "imp-bad-" + UUID.randomUUID();
        Path file = root.resolve(bucket).resolve("big.bin");
        Files.createDirectories(file.getParent());
        Files.write(file, new byte[8]);
        var oversized = new CloudObjectFileImporter(root, objects, false, false, 4).run();
        assertEquals(1, oversized.failed());
        assertTrue(objects.get(bucket, "big.bin").isEmpty());

        Path corrupt = root.resolve(bucket).resolve("bad.txt");
        Files.writeString(corrupt, "bad");
        Path meta = root.resolve(".meta").resolve(bucket).resolve("bad.txt.meta");
        Files.createDirectories(meta.getParent());
        Files.writeString(meta, "0000\t3\ttext/plain\n");
        var failed = new CloudObjectFileImporter(root, objects, false, false, 1024).run();
        assertTrue(failed.failed() >= 1);
    }
}
