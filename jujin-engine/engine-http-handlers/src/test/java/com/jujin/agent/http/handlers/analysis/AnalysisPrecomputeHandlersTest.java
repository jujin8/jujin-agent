package com.jujin.agent.http.handlers.analysis;

import com.jujin.agent.http.handlers.HttpExchangeStub;
import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;

class AnalysisPrecomputeHandlersTest {

    @Test
    void runJobDefersCompletionAfterWorkSucceeds() {
        var completed = new AtomicBoolean();
        var failed = new AtomicBoolean();

        AnalysisPrecomputeHandlers.runJob(
            () -> {},
            () -> completed.set(true),
            e -> failed.set(true));

        assertTrue(completed.get(), "成功作业必须在 work 完成后通知");
        assertFalse(failed.get());
    }

    @Test
    void precomputeResetInvokesMaintenancePortAndReturnsStatus() throws Exception {
        var store = new RecordingMaintenance();
        var ex = HttpExchangeStub.get();

        new AnalysisPrecomputeHandlers.PrecomputeReset(store).handle(ex.exchange());

        assertTrue(store.all);
        assertFalse(store.tech);
        assertEquals(200, ex.status());
        assertEquals("truncated", ((java.util.Map<?, ?>) ex.json()).get("status"));
    }

    @Test
    void precomputeResetTechOnlyTruncatesTech() throws Exception {
        var store = new RecordingMaintenance();
        var ex = HttpExchangeStub.get();

        new AnalysisPrecomputeHandlers.PrecomputeResetTech(store).handle(ex.exchange());

        assertFalse(store.all);
        assertTrue(store.tech);
        assertEquals(200, ex.status());
    }

    private static final class RecordingMaintenance
            implements com.jujin.agent.storage.port.FactorMaintenancePort {
        boolean all;
        boolean tech;
        @Override public void truncateAll() { all = true; }
        @Override public void truncateTech() { tech = true; }
    }

    @Test
    void runJobReportsFailureImmediately() {
        var completed = new AtomicBoolean();
        var failed = new AtomicBoolean();

        AnalysisPrecomputeHandlers.runJob(
            () -> { throw new IllegalStateException("boom"); },
            () -> completed.set(true),
            e -> failed.set(true));

        assertFalse(completed.get(), "失败作业不能报成完成");
        assertTrue(failed.get());
    }
}
