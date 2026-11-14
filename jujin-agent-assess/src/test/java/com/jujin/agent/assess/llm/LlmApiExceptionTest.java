package com.jujin.agent.assess.llm;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class LlmApiExceptionTest {

    @Test
    void classifiesRetryableStatuses() {
        assertFalse(LlmApiException.http(401, "bad key").retryable());
        assertFalse(LlmApiException.http(402, "no balance").retryable());
        assertFalse(LlmApiException.http(413, "too large").retryable());
        assertTrue(LlmApiException.http(429, "limited").retryable());
        assertTrue(LlmApiException.http(503, "busy").retryable());
    }

    @Test
    void keepsStatusAndProviderMessage() {
        var e = LlmApiException.http(401, "{\"error\":\"invalid key\"}");
        assertEquals(LlmApiException.Kind.HTTP, e.kind());
        assertEquals(401, e.status());
        assertTrue(e.getMessage().contains("invalid key"));
    }

    @Test
    void protocolAndInterruptedAreNotRetried() {
        assertFalse(LlmApiException.protocol("bad json").retryable());
        assertFalse(LlmApiException.interrupted("drop", null).retryable());
        assertTrue(LlmApiException.network("timeout", null).retryable());
    }
}
