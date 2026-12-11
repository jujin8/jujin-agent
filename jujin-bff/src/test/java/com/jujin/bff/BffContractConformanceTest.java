package com.jujin.bff;

import com.jujin.bff.http.BffApplication;
import com.jujin.bff.http.BffRoutes;

import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class BffContractConformanceTest {

    @Test
    void externalContractCoversEveryDocumentedBffRoute() throws Exception {
        String spec = Files.readString(repoRoot().resolve("contracts/external-app.openapi.json"));
        assertTrue(spec.contains("\"openapi\": \"3.1.0\""));
        assertEquals(21, BffRoutes.DOCUMENTED.size());
        assertTrue(spec.contains("\"provider\""));
        assertTrue(spec.contains("\"REFUNDING\""));
        assertTrue(spec.contains("\"refundRef\""));
        assertTrue(spec.contains("\"payUrl\""));
        for (var route : BffRoutes.DOCUMENTED) {
            assertTrue(spec.contains("\"" + route.path() + "\""),
                "external contract missing path " + route.path());
        }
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
