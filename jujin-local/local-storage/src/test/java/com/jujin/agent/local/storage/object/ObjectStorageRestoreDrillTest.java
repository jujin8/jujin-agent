package com.jujin.agent.local.storage.object;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;

import static org.junit.jupiter.api.Assertions.*;

class ObjectStorageRestoreDrillTest {

    @TempDir
    Path temp;

    @Test
    void backupAndRestoreKeepsObjectsAndChecksums() throws Exception {
        Path source = temp.resolve("source");
        Path backup = temp.resolve("backup");
        Path restored = temp.resolve("restored");
        var store = FileObjectStorage.at(source);
        store.put("accounts", "a/report.md", "hello".getBytes(), "text/markdown");
        store.put("runs", "a/run.md", "result".getBytes(), "text/markdown");
        copyTree(source, backup);
        copyTree(backup, restored);

        var audit = FileObjectStorage.at(restored).audit();
        assertEquals(2, audit.objects());
        assertTrue(audit.healthy());
        assertEquals(0, audit.corrupt());
        assertEquals(0, audit.orphanMetadata());
        assertEquals("hello", new String(FileObjectStorage.at(restored)
            .get("accounts", "a/report.md").orElseThrow()));
    }

    private static void copyTree(Path from, Path to) throws Exception {
        try (var files = Files.walk(from)) {
            for (Path p : files.toList()) {
                Path target = to.resolve(from.relativize(p).toString());
                if (Files.isDirectory(p)) Files.createDirectories(target);
                else {
                    Files.createDirectories(target.getParent());
                    Files.copy(p, target);
                }
            }
        }
    }
}
