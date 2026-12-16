package com.jujin.agent.local.storage.object;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class FileObjectStorageTest {

    @TempDir
    Path root;

    @Test
    void writesReadsListsAndDeletesWithChecksum() throws Exception {
        var store = FileObjectStorage.at(root);
        store.put("reports", "a/b.json", "{\"ok\":true}".getBytes(), "application/json");
        assertEquals("{\"ok\":true}", new String(store.get("reports", "a/b.json").orElseThrow()));
        assertEquals(1, store.list("reports", "a/").size());
        assertTrue(store.checksum("reports", "a/b.json").isPresent());
        assertFalse(Files.exists(root.resolve("reports").resolve(".meta")));
        store.delete("reports", "a/b.json");
        assertTrue(store.get("reports", "a/b.json").isEmpty());
        assertTrue(store.checksum("reports", "a/b.json").isEmpty());
    }

    @Test
    void detectsCorruptedObject() throws Exception {
        var store = FileObjectStorage.at(root);
        store.put("reports", "a.json", "good".getBytes(), "text/plain");
        Files.writeString(root.resolve("reports").resolve("a.json"), "corrupt");
        assertThrows(IOException.class, () -> store.get("reports", "a.json"));
    }

    @Test
    void deleteMovesToTrashAndPurgeRemovesIt() throws Exception {
        var store = FileObjectStorage.at(root);
        store.put("reports", "a.json", "a".getBytes(), "text/plain");
        store.delete("reports", "a.json");
        assertTrue(store.get("reports", "a.json").isEmpty());
        assertTrue(store.list("reports", "").isEmpty());
        try (var files = Files.walk(root.resolve(".trash"))) {
            assertTrue(files.anyMatch(Files::isRegularFile));
        }
        int removed = store.purgeTrash(java.time.Instant.now().plusSeconds(1));
        assertTrue(removed > 0);
    }

    @Test
    void listsAndRestoresTrashWithoutOverwriting() throws Exception {
        var store = FileObjectStorage.at(root);
        store.put("reports", "a.json", "a".getBytes(), "text/plain");
        store.delete("reports", "a.json");
        var trash = store.listTrash();
        assertEquals(1, trash.size());
        var item = trash.get(0);
        assertEquals("reports", item.bucket());
        assertEquals("a.json", item.key());
        store.put("reports", "a.json", "new".getBytes(), "text/plain");
        assertThrows(IOException.class, () -> store.restore("reports", "a.json", item.id()));
        store.delete("reports", "a.json");
        assertTrue(store.restore(item.bucket(), item.key(), item.id()));
        assertEquals("a", new String(store.get("reports", "a.json").orElseThrow()));
    }

    @Test
    void enforcesMaxObjectBytes() throws Exception {
        var store = FileObjectStorage.at(root, 3);
        assertThrows(IOException.class, () -> store.put("reports", "big", new byte[4], ""));
        store.put("reports", "ok", new byte[3], "");
    }

    @Test
    void enforcesBucketQuotaAndAllowsOverwriteWithinQuota() throws Exception {
        var store = FileObjectStorage.at(root, 100, 5);
        store.put("reports", "a", new byte[3], "");
        assertThrows(IOException.class, () -> store.put("reports", "b", new byte[3], ""));
        store.put("reports", "a", new byte[3], "");
        assertThrows(IOException.class, () -> store.put("reports", "c", new byte[5], ""));
        store.delete("reports", "a");
        store.put("reports", "c", new byte[5], "");
    }

    @Test
    void enforcesPerBucketLimits() throws Exception {
        var store = FileObjectStorage.at(root, 100, 0,
            Map.of("reports", 5L, "runs", 10L));
        store.put("reports", "a", new byte[5], "");
        assertThrows(IOException.class, () -> store.put("reports", "b", new byte[1], ""));
        store.put("runs", "r", new byte[10], "");
        // 未单独配置的 bucket 不受全局上限影响
        store.put("other", "x", new byte[20], "");
    }

    @Test
    void pagesObjectsWithLimitAndOffsetMatchingFullListOrder() throws Exception {
        var store = FileObjectStorage.at(root);
        for (int i = 0; i < 6; i++) {
            store.put("reports", "k" + i, ("v" + i).getBytes(), "text/plain");
            Files.setLastModifiedTime(root.resolve("reports").resolve("k" + i),
                java.nio.file.attribute.FileTime.fromMillis(1_700_000_000_000L + i * 1000L));
        }
        var all = store.list("reports", "");
        assertEquals(6, all.size());
        assertEquals("k5", all.get(0).key());
        assertEquals(all.subList(1, 4), store.list("reports", "", 3, 1));
        assertEquals(all.subList(4, 6), store.list("reports", "", 10, 4));
        assertTrue(store.list("reports", "", 10, 10).isEmpty());
        assertEquals(all, store.list("reports", "", 0, 0));
    }

    @Test
    void readsQuotaConfigFromSymbolSource() throws Exception {
        var symbols = com.jujin.freeway.ioc.symbol.SymbolSource.of(
            new com.jujin.freeway.commons.coercion.CoercerDefault(),
            com.jujin.freeway.ioc.symbol.SymbolProvider.of(() -> Map.of(
                "agent.object.max-bytes", "3",
                "agent.object.max-bucket-bytes.runs", "2"), 0));
        var store = new FileObjectStorage(root, symbols);
        assertThrows(IOException.class, () -> store.put("accounts", "big", new byte[4], ""));
        store.put("accounts", "ok", new byte[3], "");
        assertThrows(IOException.class, () -> store.put("runs", "r", new byte[3], ""));
        store.put("runs", "r", new byte[2], "");
    }

    @Test
    void failedMetaInstallRollsBackOldObject() throws Exception {
        var store = FileObjectStorage.at(root);
        store.put("reports", "a.json", "old".getBytes(), "text/plain");
        Path meta = root.resolve(".meta/reports/a.json.meta");
        Files.delete(meta);
        Files.createDirectories(meta);
        Files.writeString(meta.resolve("block"), "x");
        assertThrows(IOException.class, () -> store.put("reports", "a.json", "new".getBytes(), "text/plain"));
        assertEquals("old", new String(store.get("reports", "a.json").orElseThrow()));
    }

    @Test
    void rejectsPathTraversal() {
        var store = FileObjectStorage.at(root);
        assertThrows(IOException.class, () -> store.put("reports", "../escape", new byte[]{1}, ""));
        assertThrows(IOException.class, () -> store.put("../reports", "a", new byte[]{1}, ""));
    }
}
