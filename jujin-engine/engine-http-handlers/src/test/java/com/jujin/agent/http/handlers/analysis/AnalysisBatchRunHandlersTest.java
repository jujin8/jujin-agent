package com.jujin.agent.http.handlers.analysis;

import com.jujin.agent.http.handlers.HttpExchangeStub;
import com.jujin.agent.quant.score.BatchScoringService;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class AnalysisBatchRunHandlersTest {

    private static BatchScoringService idleService() {
        return new BatchScoringService(null, null, null, List.of());
    }

    @Test
    void batchStatusAddsLocalRunningFlag() throws Exception {
        var ex = HttpExchangeStub.get();

        new AnalysisBatchRunHandlers.BatchStatus(idleService()).handle(ex.exchange());

        assertEquals(200, ex.status());
        var body = assertInstanceOf(Map.class, ex.json());
        assertEquals(false, body.get("running"));
        assertNotNull(body.get("status"));
        assertNotNull(body.get("date"));
    }

    @Test
    void batchStopAcknowledgesCancellationRequest() throws Exception {
        var ex = HttpExchangeStub.get();

        new AnalysisBatchRunHandlers.BatchStop(idleService()).handle(ex.exchange());

        assertEquals(200, ex.status());
        assertEquals(Map.of("status", "cancelling"), ex.json());
    }
}
