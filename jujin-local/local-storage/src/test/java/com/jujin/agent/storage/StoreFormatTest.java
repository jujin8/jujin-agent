package com.jujin.agent.storage;

import com.jujin.agent.config.StoreFormat;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

class StoreFormatTest {

    // ═══════════════════════════════════════════════════════════════
    // JSON 整文件版本
    // ═══════════════════════════════════════════════════════════════

    @Test
    void jsonVersion_defaultsTo1() {
        assertEquals(1, StoreFormat.readVersion((java.util.Map<String, Object>) null));
        assertEquals(1, StoreFormat.readVersion(java.util.Map.of()));
        assertEquals(1, StoreFormat.readVersion(java.util.Map.of("code", "600519")));
    }

    @Test
    void jsonVersion_roundTrip() {
        var m = new java.util.LinkedHashMap<String, Object>();
        StoreFormat.putVersion(m, 2);
        assertEquals(2, StoreFormat.readVersion(m));
    }

    // ═══════════════════════════════════════════════════════════════
    // JSONL 头行
    // ═══════════════════════════════════════════════════════════════

    @Test
    void metaLine_roundTrip() {
        String line = StoreFormat.metaLine("diagnosis-history", 1);
        assertTrue(StoreFormat.isMetaLine(line));
        assertFalse(StoreFormat.isMetaLine("{\"date\":\"2026-08-01\"}"));
        assertFalse(StoreFormat.isMetaLine("   \n"));
    }

    @Test
    void writeMetaIfAbsent_writesOnce(@TempDir Path dir) throws Exception {
        Path f = dir.resolve("a.jsonl");
        StoreFormat.writeMetaIfAbsent(f, "news", 1);
        StoreFormat.writeMetaIfAbsent(f, "news", 1); // 幂等
        assertEquals(Optional.of(1), StoreFormat.metaVersion(f));
        assertEquals(1, Files.readAllLines(f).size()); // 仅头行
        assertTrue(StoreFormat.isMetaLine(Files.readAllLines(f).get(0)));
    }

    @Test
    void writeMetaIfAbsent_keepsLegacyFile(@TempDir Path dir) throws Exception {
        Path f = dir.resolve("legacy.jsonl");
        Files.writeString(f, "{\"date\":\"2026-08-01\",\"title\":\"t\"}\n");
        StoreFormat.writeMetaIfAbsent(f, "news", 1); // 旧文件不写头行
        assertEquals(Optional.empty(), StoreFormat.metaVersion(f));
        assertEquals(1, Files.readAllLines(f).size());
    }

    @Test
    void stripMeta_handlesHeaderAndLegacy() {
        assertEquals(List.of("{\"date\":\"x\"}"),
            StoreFormat.stripMeta(List.of(StoreFormat.metaLine("k", 1), "{\"date\":\"x\"}")));
        assertEquals(List.of("{\"date\":\"x\"}", "{\"date\":\"y\"}"),
            StoreFormat.stripMeta(List.of("{\"date\":\"x\"}", "{\"date\":\"y\"}"))); // 无头不动
        assertEquals(List.of(), StoreFormat.stripMeta(List.of()));
    }

    @Test
    void metaVersion_emptyFileIsEmpty(@TempDir Path dir) throws Exception {
        Path f = dir.resolve("empty.jsonl");
        Files.writeString(f, "\n\n");
        assertEquals(Optional.empty(), StoreFormat.metaVersion(f));
    }
}
