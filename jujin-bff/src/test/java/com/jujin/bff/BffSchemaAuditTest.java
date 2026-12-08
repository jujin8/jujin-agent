package com.jujin.bff;

import com.jujin.bff.storage.postgres.BffPostgres;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertTrue;

class BffSchemaAuditTest {

    @BeforeEach
    void pg() throws Exception {
        BffTestPg.assume();
        BffTestPg.clean();
    }

    @Test
    void accountScopedQueryIndexesExist() throws Exception {
        var pg = BffTestPg.pg();
        assertTrue(indexExists(pg, "idx_bff_wallet_tx_account_created"));
        assertTrue(indexExists(pg, "idx_bff_bill_account_created"));
        assertTrue(indexExists(pg, "idx_bff_topup_account_created"));
        assertTrue(indexExists(pg, "idx_bff_refresh_expires"));
        assertTrue(indexExists(pg, "idx_bff_user_account"));
    }

    private static boolean indexExists(BffPostgres pg, String name) throws Exception {
        try (var c = pg.open(); var ps = c.prepareStatement(
            "SELECT 1 FROM pg_indexes WHERE schemaname=current_schema() AND indexname=?")) {
            ps.setString(1, name);
            try (var rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }
}
