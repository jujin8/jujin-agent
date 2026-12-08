package com.jujin.bff;

import com.jujin.bff.http.BffApplication;

import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

class BffBoundaryTest {

    @Test
    void bffDoesNotImportEngineOrCloudJava() throws Exception {
        Path root = repoRoot().resolve("jujin-bff/src/main/java");
        try (Stream<Path> files = Files.walk(root)) {
            for (Path p : files.filter(f -> f.toString().endsWith(".java")).toList()) {
                String src = Files.readString(p);
                assertFalse(src.contains("com.jujin.agent"), p + " imports engine/local Java");
                assertFalse(src.contains("com.jujin.cloud"), p + " imports cloud Java");
            }
        }
    }

    @Test
    void contractsArePresentAndValidJsonShape() throws Exception {
        Path root = repoRoot().resolve("contracts");
        String local = Files.readString(root.resolve("local-app.openapi.json"));
        String cloud = Files.readString(root.resolve("cloud-internal.openapi.json"));
        String external = Files.readString(root.resolve("external-app.openapi.json"));
        assertTrue(local.contains("\"openapi\": \"3.1.0\""));
        assertTrue(cloud.contains("\"openapi\": \"3.1.0\""));
        assertTrue(external.contains("\"openapi\": \"3.1.0\""));
    }

    @Test
    void healthContractIsStable() {
        assertTrue(BffApplication.HEALTH_JSON.contains("\"status\":\"ok\""));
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
