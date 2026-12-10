package com.jujin.agent.cloud;

import com.jujin.agent.cloud.store.market.CloudDatasets;

import com.jujin.agent.cloud.adapter.data.CloudDataQuality;
import com.jujin.agent.cloud.adapter.data.CloudEventCoverage;


import com.jujin.agent.cloud.store.market.AdjFactorPointCache;
import com.jujin.agent.cloud.store.market.CloudDataVersionStore;
import com.jujin.agent.cloud.store.CloudDatabase;
import com.jujin.agent.cloud.store.market.PostgresAdjFactorWriter;
import com.jujin.agent.cloud.store.market.PostgresAnnouncementStore;
import com.jujin.agent.cloud.store.market.PostgresKlineWriter;
import com.jujin.agent.cloud.store.market.PostgresNewsStore;
import com.jujin.agent.storage.Market;
import com.jujin.agent.storage.model.Announcement;
import com.jujin.agent.storage.model.KlinePeriod;
import com.jujin.agent.storage.model.NewsArticle;
import com.jujin.agent.storage.port.FactorPoint;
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

class CloudDataQualityTest {

    private static final String CODE = "600519";
    private static final LocalDate D3 = LocalDate.of(2026, 12, 3);
    private static final LocalDate D4 = LocalDate.of(2026, 12, 4);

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
        if (db != null) db.close();
        PostgresTestSupport.clear();
    }

    @Test
    void cleanActiveIngestPassesL0() {
        seedClean();
        var report = new CloudDataQuality(db, versions).quality();
        assertEquals(1, report.totalBars());
        assertTrue(report.ok(), report.summary());
        assertTrue(report.summary().contains("L0 ✅"));
    }

    /** 指数 K 线 amt 非 0：说明旧伪造成交额/旁路写入漏过了口径。 */
    @Test
    void nonzeroIndexAmountIsReported() {
        seedClean();
        new PostgresKlineWriter(db, versions).upsertIndex(
            List.of(CloudTestBars.bar(D4, new BigDecimal("10"), new BigDecimal("12"),
                new BigDecimal("9"), new BigDecimal("11"), 100, new BigDecimal("10.5"))),
            "000001", Market.CN, KlinePeriod.DAILY);

        var report = new CloudDataQuality(db, versions).quality();
        assertFalse(report.ok(), report.summary());
        assertTrue(report.violations().get("行情: 指数成交额不可用") > 0,
            report.summary());
    }

    @Test
    void badBarAndSectorChangeAreReported() {
        seedClean();
        new PostgresKlineWriter(db, versions).upsert(
            List.of(CloudTestBars.bar(D3, new BigDecimal("10"), new BigDecimal("8"),
                new BigDecimal("9"), new BigDecimal("11"), 0, BigDecimal.ZERO)),
            "000001", Market.CN, KlinePeriod.DAILY);
        long sector = versions.begin(CloudDatasets.SECTOR_SNAPSHOT, "test:sector", null);
        db.db().execute("INSERT INTO cloud_sector_snapshot(source,type,as_of,name,change_pct,"
                + "stock_count,leader,ingest_id) VALUES ('eastmoney','industry',?,?,?,?,?,?)",
            D4, "白酒", 30.0, 10, CODE, sector);
        versions.promote(CloudDatasets.SECTOR_SNAPSHOT, sector, "sector-v1");

        var report = new CloudDataQuality(db, versions).quality();
        assertFalse(report.ok());
        assertTrue(report.violations().get("行情: high<low") > 0);
        assertTrue(report.violations().get("行情: OHLC 关系") > 0);
        assertTrue(report.violations().get("板块: 涨跌幅越界") > 0);
    }

    @Test
    void eventCoverageReadsActiveIngest() {
        var news = new PostgresNewsStore(db, versions);
        news.append(CODE, List.of(new NewsArticle("t1", "s1", "", D3, "")), D3);
        news.append(CODE, List.of(new NewsArticle("t2", "s2", "", D4, "")), D4);
        var announcements = new PostgresAnnouncementStore(db, versions);
        announcements.append(CODE, List.of(new Announcement("a1", CODE, "贵州茅台",
            "公告标题", "三季报", D4, "")), D4);

        var coverage = new CloudEventCoverage(db, versions);
        var newsCoverage = coverage.coverage("news");
        assertEquals(2, newsCoverage.rows());
        assertEquals(1, newsCoverage.codes());
        assertEquals(D3, newsCoverage.minDate());
        assertEquals(D4, newsCoverage.maxDate());

        var annCoverage = coverage.coverage("announcements");
        assertEquals(1, annCoverage.rows());
        assertEquals(D4, annCoverage.maxDate());

        assertThrows(IllegalArgumentException.class, () -> coverage.coverage("bars"));
        assertEquals(0, coverage.coverage("valuation").rows());
    }

    private void seedClean() {
        new PostgresKlineWriter(db, versions).upsert(
            List.of(CloudTestBars.bar(D4, new BigDecimal("10"), new BigDecimal("12"),
                new BigDecimal("9"), new BigDecimal("11"), 100, new BigDecimal("10.5"))),
            CODE, Market.CN, KlinePeriod.DAILY);
        new PostgresAdjFactorWriter(db, versions, new AdjFactorPointCache()).save(
            CODE, Market.CN, List.of(new FactorPoint(D3, 1.0), new FactorPoint(D4, 1.1)));
        assertTrue(versions.active(CloudDatasets.BARS).isPresent());
    }
}
