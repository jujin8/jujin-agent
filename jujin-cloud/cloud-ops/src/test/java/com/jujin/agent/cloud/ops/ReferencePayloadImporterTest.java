package com.jujin.agent.cloud.ops;

import com.jujin.agent.cloud.store.CloudDatabase;
import com.jujin.agent.cloud.store.market.CloudDataVersionStore;
import com.jujin.agent.cloud.store.market.CloudDatasets;
import com.jujin.agent.cloud.store.market.PostgresNewsStore;
import com.jujin.agent.cloud.store.market.PostgresAnnouncementStore;
import com.jujin.agent.cloud.store.market.PostgresValuationStore;
import com.jujin.agent.cloud.store.market.PostgresMarginStore;
import com.jujin.agent.cloud.store.market.PostgresFundFlowStore;
import com.jujin.agent.cloud.store.market.PostgresConsensusStore;
import com.jujin.agent.cloud.store.market.PostgresSectorStore;

import com.jujin.agent.cloud.PostgresTestSupport;
import com.jujin.freeway.commons.coercion.CoercerDefault;
import com.jujin.freeway.ioc.symbol.SymbolProvider;
import com.jujin.freeway.ioc.symbol.SymbolSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.sql.DriverManager;
import java.time.LocalDate;

import static org.junit.jupiter.api.Assertions.*;

class ReferencePayloadImporterTest {

    @TempDir
    Path temp;

    private CloudDatabase db;
    private CloudDataVersionStore versions;
    private ReferencePayloadImporter importer;

    @BeforeEach
    void setUp() {
        PostgresTestSupport.configure();
        db = new CloudDatabase(SymbolSource.of(new CoercerDefault(),
            SymbolProvider.systemProperties()));
        versions = new CloudDataVersionStore(db);
        importer = new ReferencePayloadImporter(db, versions);
    }

    @AfterEach
    void tearDown() {
        if (db != null) {
            for (String dataset : new String[]{
                CloudDatasets.NEWS, CloudDatasets.ANNOUNCEMENTS,
                CloudDatasets.VALUATION, CloudDatasets.MARGIN,
                CloudDatasets.FUNDFLOW, CloudDatasets.CONSENSUS,
                CloudDatasets.SECTOR_SNAPSHOT, CloudDatasets.SECTOR_HEAT}) {
                db.db().execute("DELETE FROM cloud_data_version WHERE dataset = ?", dataset);
            }
            db.db().execute("DELETE FROM cloud_data_ingest WHERE source LIKE 'reference.db:%'");
            for (String table : new String[]{"cloud_news", "cloud_announcements", "cloud_valuation",
                "cloud_margin", "cloud_fundflow", "cloud_consensus", "cloud_sector_snapshot",
                "cloud_sector_heat"}) {
                db.db().execute("DELETE FROM " + table);
            }
            db.close();
        }
        PostgresTestSupport.clear();
    }

    @Test
    void importsPayloadTablesAndReadersUseActiveIngest() throws Exception {
        Path source = temp.resolve("reference.db");
        try (var conn = DriverManager.getConnection("jdbc:sqlite:" + source);
             var stmt = conn.createStatement()) {
            stmt.execute("CREATE TABLE news (code TEXT, as_of TEXT, id TEXT, payload TEXT)");
            stmt.execute("CREATE TABLE announcements (code TEXT, as_of TEXT, id TEXT, payload TEXT)");
            stmt.execute("CREATE TABLE valuation (code TEXT, as_of TEXT, payload TEXT)");
            stmt.execute("CREATE TABLE margin (code TEXT, as_of TEXT, payload TEXT)");
            stmt.execute("CREATE TABLE fundflow (code TEXT, as_of TEXT, payload TEXT)");
            stmt.execute("CREATE TABLE consensus (code TEXT, as_of TEXT, payload TEXT)");
            stmt.execute("CREATE TABLE sector_snapshot (source TEXT, type TEXT, as_of TEXT, name TEXT, "
                + "change_pct REAL, stock_count INTEGER, leader TEXT)");
            stmt.execute("CREATE TABLE sector_heat (as_of TEXT, payload TEXT)");

            stmt.execute("INSERT INTO news VALUES ('600519','2026-11-01','n1',"
                + "'{\"date\":\"2026-11-01\",\"title\":\"Title\",\"text\":\"Body\"}')");
            stmt.execute("INSERT INTO announcements VALUES ('600519','2026-11-02','a1',"
                + "'{\"date\":\"2026-11-02\",\"title\":\"Ann\",\"type\":\"分红\","
                + "\"pdf\":\"https://x/finalpage/2026-11-02/a.pdf\"}')");
            stmt.execute("INSERT INTO valuation VALUES ('600519','2026-10-31',"
                + "'{\"date\":\"2026-10-31\",\"peTtm\":20,\"pbMrq\":3,\"psTtm\":4,"
                + "\"pcfOcfTtm\":5,\"totalMcap\":100}')");
            stmt.execute("INSERT INTO margin VALUES ('600519','2026-10-31',"
                + "'{\"date\":\"2026-10-31\",\"financeBal\":10,\"financeBuy\":1,"
                + "\"financeNetBuy\":0.1,\"financeNetBuy3D\":0.2,\"financeNetBuy5D\":0.3,"
                + "\"financeNetBuy10D\":0.4,\"ratioPct\":1.1,\"secBal\":2}')");
            stmt.execute("INSERT INTO fundflow VALUES ('600519','2026-10-31',"
                + "'{\"date\":\"2026-10-31\",\"content\":\"flow text\"}')");
            stmt.execute("INSERT INTO consensus VALUES ('600519','2026-10-31',"
                + "'{\"date\":\"2026-10-31\",\"fiscalYear\":2026,\"analystCount\":5,"
                + "\"eps\":2.5,\"pe\":20,\"peg\":1.2}')");
            stmt.execute("INSERT INTO sector_snapshot VALUES ('eastmoney','industry','2026-10-31',"
                + "'白酒',1.5,20,'600519')");
            stmt.execute("INSERT INTO sector_snapshot VALUES ('eastmoney','industry','2026-10-31',"
                + "'银行',-0.5,30,'000001')");
            stmt.execute("INSERT INTO sector_heat VALUES ('2026-10-31','{\"白酒\":0.8}')");
        }

        var results = importer.importAndPromote(source, "test-payload-v1");
        assertEquals(8, results.size());
        var news = new PostgresNewsStore(db, versions);
        assertEquals(LocalDate.parse("2026-11-01"), news.latestDate("600519").orElseThrow());
        assertEquals(1, news.queryAll("600519").size());

        var announcements = new PostgresAnnouncementStore(db, versions);
        assertEquals(1, announcements.recent("600519",
            LocalDate.parse("2026-11-01"), LocalDate.parse("2026-11-03")).size());

        var valuations = new PostgresValuationStore(db, versions);
        assertEquals(1, valuations.query("600519", LocalDate.parse("2026-11-04")).size());
        assertEquals(20, valuations.query("600519", LocalDate.parse("2026-11-04"))
            .getFirst().peTtm().doubleValue());

        assertEquals(1, new PostgresMarginStore(db, versions)
            .query("600519", LocalDate.parse("2026-11-04")).size());
        assertEquals("flow text", new PostgresFundFlowStore(db, versions)
            .queryAll("600519").getFirst().content());
        assertEquals(1, new PostgresConsensusStore(db, versions)
            .querySnapshots("600519", LocalDate.parse("2026-11-04")).size());

        var sectors = new PostgresSectorStore(db, versions);
        assertEquals(LocalDate.parse("2026-10-31"), sectors.latestDate("eastmoney", "industry")
            .orElseThrow());
        assertEquals(2, sectors.query("eastmoney", "industry", null, null).getFirst().sectors().size());
        assertEquals(1, sectors.distinctSources().size());
        assertEquals("2@2026-10-31", sectors.signature());
    }
}
