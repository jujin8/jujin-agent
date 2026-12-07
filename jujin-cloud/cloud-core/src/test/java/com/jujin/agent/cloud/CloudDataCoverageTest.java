package com.jujin.agent.cloud;

import com.jujin.agent.cloud.adapter.data.CloudDataCoverage;


import com.jujin.agent.cloud.store.CloudDataVersionStore;
import com.jujin.agent.cloud.store.CloudDatabase;
import com.jujin.agent.cloud.store.QuoteSqliteImporter;
import com.jujin.agent.storage.port.DataCoveragePort;
import com.jujin.freeway.commons.coercion.CoercerDefault;
import com.jujin.freeway.ioc.symbol.SymbolProvider;
import com.jujin.freeway.ioc.symbol.SymbolSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;

import static org.junit.jupiter.api.Assertions.*;

class CloudDataCoverageTest {

    private CloudDatabase db;
    private CloudDataVersionStore versions;
    private CloudDataCoverage coverage;

    @BeforeEach
    void setUp() {
        PostgresTestSupport.configure();
        db = new CloudDatabase(SymbolSource.of(new CoercerDefault(),
            SymbolProvider.systemProperties()));
        versions = new CloudDataVersionStore(db);
        coverage = new CloudDataCoverage(db, versions);
    }

    @AfterEach
    void tearDown() {
        if (db != null) db.close();
        PostgresTestSupport.clear();
    }

    @Test
    void emptyWhenNoActiveIngest() {
        var c = coverage.coverage(DataCoveragePort.Dataset.QUOTE);
        assertEquals(0, c.rows());
        assertEquals(0, c.codes());
        assertNull(c.latest());
    }

    @Test
    void countsOnlyActiveQuoteIngest() {
        long ingest = versions.begin(QuoteSqliteImporter.BARS, "test:quote", null);
        db.db().execute("INSERT INTO cloud_bars(code,market,period,is_index,d,o,h,l,c,v,amt,ingest_id) "
                + "VALUES ('600519','CN','D',0,?,10,11,9,10,100,1000,?)",
            LocalDate.of(2026, 12, 4), ingest);
        db.db().execute("INSERT INTO cloud_bars(code,market,period,is_index,d,o,h,l,c,v,amt,ingest_id) "
                + "VALUES ('000001','CN','D',0,?,10,11,9,10,100,1000,?)",
            LocalDate.of(2026, 12, 4), ingest);
        versions.loaded(ingest, 2, "2026-12-04", "2026-12-04");
        versions.promote(QuoteSqliteImporter.BARS, ingest, "v1");

        var c = coverage.coverage(DataCoveragePort.Dataset.QUOTE);
        assertEquals(2, c.rows());
        assertEquals(2, c.codes());
        assertEquals(LocalDate.of(2026, 12, 4), c.latest());
    }
}
