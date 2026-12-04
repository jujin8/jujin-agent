package com.jujin.bff;

import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class BffContractConformanceTest {

    @Test
    void externalContractContainsHealthAndUsesBffPrefix() throws Exception {
        String spec = Files.readString(repoRoot().resolve("contracts/external-app.openapi.json"));
        assertTrue(spec.contains("\"/healthz\""));
        assertTrue(spec.contains("\"/bff/v1/chat/stream\""));
        assertTrue(spec.contains("\"openapi\": \"3.1.0\""));
        assertEquals("/bff/v1/", BffApplication.EXTERNAL_PREFIX);
        assertEquals("/internal/v1/", BffApplication.INTERNAL_PREFIX);
    }

    private static Path repoRoot() {
        Path p = Path.of(System.getProperty("basedir", System.getProperty("user.dir")));
        while (p != null && !Files.isDirectory(p.resolve("contracts"))) p = p.getParent();
        assertNotNull(p, "repository root not found");
        return p;
    }
}
