package com.jujin.agent.cloud.store.market;

import com.jujin.agent.cloud.store.CloudDatabase;

import com.jujin.agent.cloud.PostgresTestSupport;
import com.jujin.freeway.commons.coercion.CoercerDefault;
import com.jujin.freeway.db.Row;
import com.jujin.freeway.ioc.symbol.SymbolProvider;
import com.jujin.freeway.ioc.symbol.SymbolSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class CloudBarPartitionManagerTest {

    private CloudDatabase db;
    private CloudBarPartitionManager partitions;

    @BeforeEach
    void setUp() {
        PostgresTestSupport.configure();
        db = new CloudDatabase(SymbolSource.of(new CoercerDefault(),
            SymbolProvider.systemProperties()));
        partitions = new CloudBarPartitionManager(db);
    }

    @AfterEach
    void tearDown() {
        if (db != null) db.close();
        PostgresTestSupport.clear();
    }

    @Test
    void ensureYearIsIdempotentAndCreatesPartition() {
        partitions.ensureYear(2035);
        partitions.ensureYear(2035);
        var name = db.db().query("SELECT to_regclass('cloud_bars_y2035') AS t")
            .one(Row.class).map(r -> r.asString("t")).orElse(null);
        assertEquals("cloud_bars_y2035", name);
    }
}
