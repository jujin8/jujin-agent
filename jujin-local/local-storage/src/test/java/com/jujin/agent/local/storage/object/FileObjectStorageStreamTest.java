package com.jujin.agent.local.storage.object;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class FileObjectStorageStreamTest {

    @TempDir
    Path root;

    @Test
    void streamRoundTripWritesChecksum() throws Exception {
        var store = FileObjectStorage.at(root);
        store.putStream("reports", "stream.md", new ByteArrayInputStream("stream".getBytes()),
            6, "text/markdown");
        try (var in = store.getStream("reports", "stream.md").orElseThrow()) {
            assertEquals("stream", new String(in.readAllBytes()));
        }
        assertTrue(store.checksum("reports", "stream.md").isPresent());
    }

    @Test
    void streamEnforcesMaxBytesWhenSizeUnknown() {
        var store = FileObjectStorage.at(root, 4);
        assertThrows(IOException.class, () -> store.putStream("reports", "big",
            new ByteArrayInputStream(new byte[5]), -1, ""));
        assertThrows(IOException.class, () -> store.putStream("reports", "big2",
            new ByteArrayInputStream(new byte[0]), 5, ""));
    }
}
