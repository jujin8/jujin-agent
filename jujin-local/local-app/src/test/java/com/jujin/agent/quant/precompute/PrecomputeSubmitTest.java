package com.jujin.agent.quant.precompute;

import com.jujin.agent.runtime.job.JobStore;
import com.jujin.agent.runtime.job.JobStoreSubmissionPort;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class PrecomputeSubmitTest {

    @Test
    void durableSubmitQueuesModeAndDateRange() {
        var captured = new AtomicReference<JobStoreSubmissionPort.Submission>();
        JobStoreSubmissionPort submissions = new JobStoreSubmissionPort() {
            @Override public Optional<JobStore.Job> submit(Submission submission) {
                captured.set(submission);
                return Optional.of(submission.job());
            }
            @Override public boolean durable() { return true; }
        };
        var service = new FactorPrecomputeService(null, null, null, null, null, null,
            null, null, null, null, null, null, null, submissions);

        var job = service.submitAll("acct-1",
            LocalDate.parse("2026-11-01"), LocalDate.parse("2026-11-03"));

        assertEquals("precompute", job.kind());
        var submitted = captured.get();
        assertNotNull(submitted);
        assertEquals("acct-1", submitted.accountId());
        assertEquals("all", submitted.payload().get("mode"));
        assertEquals("2026-11-01", submitted.payload().get("from"));
        assertEquals("2026-11-03", submitted.payload().get("to"));
        assertEquals(JobStore.RUNNING, submitted.job().state());
    }
}
