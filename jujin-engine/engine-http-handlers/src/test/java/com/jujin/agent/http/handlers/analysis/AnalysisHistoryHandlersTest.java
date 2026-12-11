package com.jujin.agent.http.handlers.analysis;

import com.jujin.agent.http.handlers.HttpExchangeStub;
import com.jujin.agent.http.support.ApiException;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class AnalysisHistoryHandlersTest {

    @Test
    void historyRangeRejectsInvalidDateBeforeTouchingStore() {
        var ex = HttpExchangeStub.of("GET", "/api/history", Map.of("from", "not-a-date"),
            Map.of(), null);

        var error = assertThrows(ApiException.class,
            () -> new AnalysisHistoryHandlers.HistoryRange(null, null).handle(ex.exchange()));

        assertEquals(400, error.status());
        assertTrue(error.getMessage().contains("YYYY-MM-DD"));
    }

    @Test
    void compareRejectsMissingCodes() {
        var ex = HttpExchangeStub.get();

        var error = assertThrows(ApiException.class,
            () -> new AnalysisHistoryHandlers.Compare(null, null).handle(ex.exchange()));

        assertEquals(400, error.status());
        assertTrue(error.getMessage().contains("codes"));
    }
}
