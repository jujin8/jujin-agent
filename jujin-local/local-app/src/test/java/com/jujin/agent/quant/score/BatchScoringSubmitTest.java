package com.jujin.agent.quant.score;

import com.jujin.agent.quant.contract.StockScore;
import com.jujin.agent.runtime.job.JobStore;
import com.jujin.agent.runtime.job.JobStoreSubmissionPort;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class BatchScoringSubmitTest {

    @Test
    void durableSubmitPersistsInitialJobAndQueuePayload() {
        var captured = new AtomicReference<JobStoreSubmissionPort.Submission>();
        JobStoreSubmissionPort submission = new JobStoreSubmissionPort() {
            @Override public Optional<JobStore.Job> submit(Submission submission) {
                captured.set(submission);
                return Optional.of(submission.job());
            }
            @Override public boolean durable() { return true; }
        };
        var service = new BatchScoringService(new EmptyRepository(), null, null,
            List.of(), null, submission);

        var status = service.submit("acct-1");

        assertEquals("running", status.status());
        var submitted = captured.get();
        assertNotNull(submitted);
        assertEquals("acct-1", submitted.accountId());
        assertEquals(BatchScoringService.KIND, submitted.job().kind());
        assertEquals(JobStore.RUNNING, submitted.job().state());
        assertEquals(status.date().toString(), submitted.job().data().get("date"));
        assertTrue(submitted.payload().isEmpty());
    }

    private static final class EmptyRepository implements BatchScoreRepository {
        @Override public List<StockScore> read(LocalDate date) { return List.of(); }
        @Override public void write(LocalDate date, List<StockScore> scores) { }
        @Override public int count(LocalDate date) { return 0; }
        @Override public Optional<LocalDate> latestDateOnOrBefore(LocalDate date) { return Optional.empty(); }
    }
}
