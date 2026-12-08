package com.jujin.bff;

import com.jujin.bff.storage.postgres.BffPostgres;
import com.jujin.bff.storage.postgres.BffPostgresReadiness;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BffReadinessTest {

    @Test
    void reportsReadyForReachableDatabase() throws Exception {
        BffTestPg.assume();
        assertTrue(new BffPostgresReadiness(BffTestPg.pg()).ready());
    }

    @Test
    void reportsNotReadyWhenDatabaseIsUnreachable() throws Exception {
        // 无监听端口：构造仍成功，readiness 必须返回 false 而不是抛异常。
        var pg = new BffPostgres("jdbc:postgresql://127.0.0.1:1/none", "x", "x");
        assertFalse(new BffPostgresReadiness(pg).ready());
    }
}
