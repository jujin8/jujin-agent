package com.jujin.agent.local.market.collect;

import com.jujin.agent.runtime.job.JobStore;
import com.jujin.agent.runtime.job.JobStoreSubmissionPort;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

import java.time.LocalDate;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class DataBackfillSubmitTest {

    @TempDir
    Path home;

    @Test
    void durableSubmitQueuesDataBackfillPayload() {
        var captured = new AtomicReference<JobStoreSubmissionPort.Submission>();
        JobStoreSubmissionPort submissions = new JobStoreSubmissionPort() {
            @Override public Optional<JobStore.Job> submit(Submission submission) {
                captured.set(submission);
                return Optional.of(submission.job());
            }
            @Override public boolean durable() { return true; }
        };
        var service = new DataBackfillService(home, null, null, null, null, null, null, null,
            null, null, null, null, null, null, null, null, null, null, submissions);

        var progress = service.submit("acct-1", Set.of("periods"),
            java.util.List.of("600519"), LocalDate.parse("2026-11-01"), false);

        assertEquals("running", progress.status);
        var submitted = captured.get();
        assertNotNull(submitted);
        assertEquals("data-backfill", submitted.job().kind());
        assertEquals("acct-1", submitted.accountId());
        assertEquals("periods", submitted.payload().get("phases"));
        assertEquals("600519", submitted.payload().get("codes"));
        assertEquals("2026-11-01", submitted.payload().get("sinceDate"));
    }
}
