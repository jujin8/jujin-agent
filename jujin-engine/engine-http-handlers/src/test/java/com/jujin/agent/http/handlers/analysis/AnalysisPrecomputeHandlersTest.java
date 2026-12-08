package com.jujin.agent.http.handlers.analysis;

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
