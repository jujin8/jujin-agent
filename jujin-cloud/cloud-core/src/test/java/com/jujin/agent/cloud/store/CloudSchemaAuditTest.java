package com.jujin.agent.cloud.store;

import com.jujin.agent.cloud.PostgresTestSupport;
import com.jujin.freeway.commons.coercion.CoercerDefault;
import com.jujin.freeway.ioc.symbol.SymbolProvider;
import com.jujin.freeway.ioc.symbol.SymbolSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class CloudSchemaAuditTest {

    private CloudDatabase db;

    @BeforeEach
    void setUp() {
        PostgresTestSupport.configure();
        db = new CloudDatabase(SymbolSource.of(new CoercerDefault(),
            SymbolProvider.systemProperties()));
    }

    @AfterEach
    void tearDown() {
        if (db != null) db.close();
        PostgresTestSupport.clear();
    }

    @Test
    void objectAuditColumnsAreNotNullAndQueryIndexesExist() {
        assertFalse(nullable("cloud_object", "updated_at"));
        assertFalse(nullable("cloud_object", "content_type"));
        assertFalse(nullable("cloud_object_archive", "content_type"));
        assertTrue(indexExists("idx_cloud_object_updated_at"));
        assertEquals("l", compression("cloud_object", "content"));
        assertEquals("l", compression("cloud_object_archive", "content"));
        assertTrue(indexExists("idx_cloud_session_account_updated"));
        assertTrue(indexExists("idx_cloud_schedule_due"));
        assertTrue(indexExists("idx_cloud_schedule_run_history"));
        assertTrue(indexExists("idx_cloud_scheduler_run_job_started"));
        assertFalse(indexExists("idx_cloud_object_prefix"));
        assertFalse(indexExists("idx_cloud_session_event_order"));
    }

    private boolean nullable(String table, String column) {
        return db.db().query("SELECT is_nullable FROM information_schema.columns "
                + "WHERE table_schema=current_schema() AND table_name=? AND column_name=?",
            table, column).one(com.jujin.freeway.db.Row.class)
            .map(r -> "YES".equals(r.asString("is_nullable"))).orElse(true);
    }

    private String compression(String table, String column) {
        return db.db().query("SELECT attcompression FROM pg_attribute "
                + "WHERE attrelid = ?::regclass AND attname=? AND attnum > 0",
            table, column).one(com.jujin.freeway.db.Row.class)
            .map(r -> r.asString("attcompression")).orElse("");
    }

    private boolean indexExists(String name) {
        return db.db().query("SELECT 1 AS present FROM pg_indexes WHERE schemaname=current_schema() "
                + "AND indexname=?", name).one(com.jujin.freeway.db.Row.class).isPresent();
    }
}
