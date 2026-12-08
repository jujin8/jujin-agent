package com.jujin.agent.local.storage.object;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class FileObjectStorageAuditTest {

    @TempDir
    Path root;

    @Test
    void auditDetectsMissingMetadataAndCorruption() throws Exception {
        var store = FileObjectStorage.at(root);
        store.put("reports", "ok.json", "ok".getBytes(), "application/json");
        store.put("reports", "bad.json", "good".getBytes(), "application/json");
        Files.delete(root.resolve(".meta/reports/ok.json.meta"));
        Files.writeString(root.resolve("reports/bad.json"), "corrupt");

        var result = store.audit();
        assertEquals(2, result.objects());
        assertEquals(1, result.missingMetadata());
        assertEquals(1, result.corrupt());
        assertFalse(result.healthy());
        assertFalse(result.issues().isEmpty());
        assertEquals(2, result.buckets().get("reports").objects());
    }

    @Test
    void auditReportsOrphanMetadata() throws Exception {
        var store = FileObjectStorage.at(root);
        store.put("reports", "a.json", "a".getBytes(), "application/json");
        Files.delete(root.resolve("reports/a.json"));
        var result = store.audit();
        assertEquals(1, result.orphanMetadata());
        assertFalse(result.healthy());
    }
}
