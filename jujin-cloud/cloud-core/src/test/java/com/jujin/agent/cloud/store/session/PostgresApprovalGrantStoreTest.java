package com.jujin.agent.cloud.store.session;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class PostgresApprovalGrantStoreTest {
    @Test
    void approvalGrantTtlSaturatesInsteadOfOverflowingIntoExpiredTimestamp() {
        assertEquals(Long.MAX_VALUE,
            PostgresApprovalGrantStore.expiresAt(Long.MAX_VALUE - 10, 100));
        assertEquals(1_000L, PostgresApprovalGrantStore.expiresAt(1_000L, 0));
        assertEquals(1_000L, PostgresApprovalGrantStore.expiresAt(1_000L, -1));
        assertEquals(1_500L, PostgresApprovalGrantStore.expiresAt(1_000L, 500));
    }
}
