package com.jujin.bff;

import com.jujin.bff.storage.postgres.BffPostgres;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.*;

@Tag("postgres")
class BffPostgresBaselineTest {

    @BeforeEach
    void pg() throws Exception {
        BffTestPg.assume();
        BffTestPg.clean();
    }

    @Test
    void v9IsTheOnlyBaselineVersionAndFullSchemaExists() throws Exception {
        var pg = BffTestPg.pg();
        try (var c = pg.open(); var st = c.createStatement();
             var rs = st.executeQuery("SELECT version, checksum FROM bff_schema_version ORDER BY version")) {
            assertTrue(rs.next());
            assertEquals(9, rs.getInt(1));
            assertNotNull(rs.getString(2));
            int version = 9;
            while (rs.next()) {
                version = rs.getInt(1);
                assertTrue(version >= 10, "V1–V8 的历史账本行必须已清理");
                assertNotNull(rs.getString(2));
            }
            assertEquals(12, version, "应包含 V10–V12 增量迁移");
        }
        try (var c = pg.open(); var st = c.createStatement()) {
            for (String table : new String[]{
                "bff_wallet", "bff_wallet_tx", "bff_bill", "bff_topup",
                "bff_refresh_token", "bff_user", "bff_login_rate", "bff_payment_event",
                "bff_payment_event_archive"}) {
                try (var rs = st.executeQuery("SELECT to_regclass('" + table + "')")) {
                    assertTrue(rs.next() && rs.getString(1) != null, "缺少表 " + table);
                }
            }
        }
    }

    @Test
    void existingV9LedgerAdoptsTheNewBaselineChecksumWithoutReplaying() throws Exception {
        var pg = BffTestPg.pg();
        try (var c = pg.open(); var st = c.createStatement()) {
            st.executeUpdate("UPDATE bff_schema_version SET checksum='legacy-v9-checksum' WHERE version=9");
        }
        pg.migrate();
        try (var c = pg.open(); var st = c.createStatement();
             var rs = st.executeQuery("SELECT checksum FROM bff_schema_version WHERE version=9")) {
            assertTrue(rs.next());
            assertNotEquals("legacy-v9-checksum", rs.getString(1));
            assertFalse(rs.next());
        }
    }

    @Test
    void manifestOnlyListsTheBaseline() throws Exception {
        try (var in = getClass().getClassLoader()
                .getResourceAsStream("db/schema/bff/migrations.txt")) {
            assertNotNull(in);
            String manifest = new String(in.readAllBytes(), StandardCharsets.UTF_8).strip();
            assertEquals("V9__baseline.sql\nV10__payment_event_claim_token.sql\n"
                + "V11__refund_reason_reissue.sql\n"
                + "V12__payment_event_archive.sql", manifest);
        }
    }
}
