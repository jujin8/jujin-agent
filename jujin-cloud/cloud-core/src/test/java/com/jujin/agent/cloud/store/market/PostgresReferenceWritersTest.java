package com.jujin.agent.cloud.store.market;

import com.jujin.agent.cloud.store.CloudDatabase;

import com.jujin.agent.cloud.PostgresTestSupport;
import com.jujin.agent.market.client.MarginClient;
import com.jujin.agent.market.client.ValuationClient;
import com.jujin.agent.storage.model.SectorEntry;
import com.jujin.agent.storage.port.ConsensusRecord;
import com.jujin.freeway.commons.coercion.CoercerDefault;
import com.jujin.freeway.ioc.symbol.SymbolProvider;
import com.jujin.freeway.ioc.symbol.SymbolSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class PostgresReferenceWritersTest {

    private CloudDatabase db;
    private CloudDataVersionStore versions;

    @BeforeEach
    void setUp() {
        PostgresTestSupport.configure();
        db = new CloudDatabase(SymbolSource.of(new CoercerDefault(),
            SymbolProvider.systemProperties()));
        versions = new CloudDataVersionStore(db);
    }

    @AfterEach
    void tearDown() {
        if (db != null) {
            for (String dataset : new String[]{
                CloudDatasets.VALUATION, CloudDatasets.MARGIN,
                CloudDatasets.FUNDFLOW, CloudDatasets.CONSENSUS,
                CloudDatasets.SECTOR_SNAPSHOT}) {
                db.db().execute("DELETE FROM cloud_data_version WHERE dataset = ?", dataset);
            }
            db.db().execute("DELETE FROM cloud_data_ingest WHERE source LIKE 'live:%'");
            for (String table : new String[]{"cloud_valuation", "cloud_margin", "cloud_fundflow",
                "cloud_consensus", "cloud_sector_snapshot", "cloud_sector_heat"}) {
                db.db().execute("DELETE FROM " + table);
            }
            db.close();
        }
        PostgresTestSupport.clear();
    }

    @Test
    void valuationMarginFundFlowConsensusAndSectorWriteThenRead() {
        var d = LocalDate.parse("2026-11-03");
        var valuation = new PostgresValuationStore(db, versions);
        valuation.append("600519", List.of(new com.jujin.agent.storage.port.ValuationRecord(d,
            new BigDecimal("20"), new BigDecimal("3"), new BigDecimal("4"),
            new BigDecimal("5"), new BigDecimal("100"))));
        assertEquals(1, valuation.query("600519", d).size());
        assertEquals(20, valuation.query("600519", d).getFirst().peTtm().intValue());

        var margin = new PostgresMarginStore(db, versions);
        margin.append("600519", List.of(new com.jujin.agent.storage.port.MarginRecord(d,
            new BigDecimal("10"), new BigDecimal("1"), new BigDecimal("0.5"),
            new BigDecimal("0.2"), new BigDecimal("0.3"), new BigDecimal("0.4"),
            new BigDecimal("1.1"), new BigDecimal("2"), "贵州茅台",
            new BigDecimal("0.5"), null, null)));
        assertEquals(1, margin.query("600519", d).size());
        assertFalse(margin.queryText("600519", d).isEmpty());

        var flow = new PostgresFundFlowStore(db, versions);
        flow.append("600519", "flow text", d);
        assertEquals("flow text", flow.queryAll("600519").getFirst().content());

        var consensus = new PostgresConsensusStore(db, versions);
        consensus.append("600519", d, List.of(new ConsensusRecord("2026", 5,
            2.5, 20.0, 1.2)));
        assertEquals(1, consensus.querySnapshots("600519", d).size());

        var sector = new PostgresSectorStore(db, versions);
        sector.append("eastmoney", "industry", d, List.of(
            new SectorEntry("白酒", 1.5, 20, "600519"),
            new SectorEntry("银行", -0.5, 30, "000001")));
        assertEquals(2, sector.query("eastmoney", "industry", d, d)
            .getFirst().sectors().size());
        assertEquals("2@2026-11-03", sector.signature());
    }
}
