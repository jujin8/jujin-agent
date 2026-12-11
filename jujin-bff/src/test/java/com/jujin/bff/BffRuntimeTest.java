package com.jujin.bff;

import com.jujin.bff.http.BffApplication;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.math.BigDecimal;
import java.nio.file.Path;
import java.time.Duration;

import static org.junit.jupiter.api.Assertions.*;

class BffRuntimeTest {

    @BeforeEach
    void pg() throws Exception {
        BffTestPg.assume();
        BffTestPg.clean();
    }

    @Test
    void closeStopsHttpAndReconciler(@TempDir Path dir) throws Exception {
        var config = new BffApplication.Config("http://127.0.0.1:1", "u".repeat(32),
            "jujin-users", "jujin-bff", "a".repeat(32), "jujin-bff", "jujin-agent",
            120, Duration.ofSeconds(2), 900, 3600, 10,
            "", "", 1,
            300, 24, new BigDecimal("10.00"), "", "",
            BffTestPg.url(), BffTestPg.user(), BffTestPg.password(), 0);
        var runtime = BffApplication.start(0, config);
        assertFalse(runtime.reconcilerStopped());
        runtime.close();
        assertTrue(runtime.reconcilerStopped());
        // close 幂等
        runtime.close();
    }
}
