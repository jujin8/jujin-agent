package com.jujin.agent.cloud.store.market;

import com.jujin.agent.cloud.store.CloudDatabase;

import com.jujin.agent.cloud.PostgresTestSupport;
import com.jujin.agent.storage.Market;
import com.jujin.agent.storage.model.KlinePeriod;
import com.jujin.agent.storage.port.FactorPoint;
import com.jujin.freeway.commons.coercion.CoercerDefault;
import com.jujin.freeway.db.Row;
import com.jujin.freeway.ioc.symbol.SymbolProvider;
import com.jujin.freeway.ioc.symbol.SymbolSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class PostgresKlineStoreTest {

    private CloudDatabase db;
    private CloudDataVersionStore versions;
    private AdjFactorPointCache factors;
    private PostgresKlineWriter barWriter;
    private PostgresAdjFactorWriter adjWriter;
    private PostgresKlineStore reader;

    @BeforeEach
    void setUp() {
        PostgresTestSupport.configure();
        db = new CloudDatabase(SymbolSource.of(new CoercerDefault(),
            SymbolProvider.systemProperties()));
        versions = new CloudDataVersionStore(db);
        factors = new AdjFactorPointCache();
        barWriter = new PostgresKlineWriter(db, versions);
        adjWriter = new PostgresAdjFactorWriter(db, versions, factors);
        reader = new PostgresKlineStore(db, versions, factors);
    }

    @AfterEach
    void tearDown() {
        if (db != null) {
            db.db().execute("DELETE FROM cloud_data_version WHERE dataset = ?",
                CloudDatasets.BARS);
            db.db().execute("DELETE FROM cloud_data_version WHERE dataset = ?",
                CloudDatasets.ADJ_FACTOR);
            db.db().execute("DELETE FROM cloud_data_ingest WHERE source IN (?, ?)",
                "live:kline", "live:adj-factor");
            db.db().execute("DELETE FROM cloud_bars");
            db.db().execute("DELETE FROM cloud_adj_factor");
            db.close();
        }
        PostgresTestSupport.clear();
    }

    @Test
    void factorReplacementInvalidatesCachedSeries() {
        LocalDate day = LocalDate.parse("2026-11-03");
        LocalDate earlier = day.minusDays(10);
        barWriter.upsert(List.of(
            bar(earlier, "10"),
            bar(day, "12")), "600519", Market.CN, KlinePeriod.DAILY);

        adjWriter.save("600519", Market.CN, List.of(
            new FactorPoint(day.minusDays(20), 1.0),
            new FactorPoint(day, 1.2)));
        var first = reader.query("600519", Market.CN, KlinePeriod.DAILY, earlier, day);
        assertEquals(10 * (1.0 / 1.2), first.getFirst().close().doubleValue(), 1e-9);
        assertEquals(12.0, first.getLast().close().doubleValue(), 1e-9);
        assertEquals(1, factors.size(), "同一股票只应缓存一份因子");

        // 同一 live ingest 原地替换：写入方失效缓存，下一次读取必须用新因子
        adjWriter.save("600519", Market.CN, List.of(
            new FactorPoint(day.minusDays(20), 0.6),
            new FactorPoint(day, 1.2)));
        var second = reader.query("600519", Market.CN, KlinePeriod.DAILY, earlier, day);
        assertEquals(10 * (0.6 / 1.2), second.getFirst().close().doubleValue(), 1e-9);
        assertEquals(12.0, second.getLast().close().doubleValue(), 1e-9);
        assertEquals(1, factors.size());
    }

    @Test
    void futureFactorPointDoesNotRescaleHistoryBeforeEvent() {
        LocalDate day = LocalDate.parse("2026-11-03");
        LocalDate earlier = day.minusDays(10);
        barWriter.upsert(List.of(bar(earlier, "10"), bar(day, "12")),
            "600519", Market.CN, KlinePeriod.DAILY);
        adjWriter.save("600519", Market.CN, List.of(
            new FactorPoint(day.minusDays(20), 1.0),
            new FactorPoint(day, 1.2),
            new FactorPoint(day.plusDays(10), 1.5)));

        var adjusted = reader.query("600519", Market.CN, KlinePeriod.DAILY, earlier, day);
        assertEquals(10 * (1.0 / 1.2), adjusted.getFirst().close().doubleValue(), 1e-9,
            "未来除权点不能提前缩放当前历史");
        assertEquals(12.0, adjusted.getLast().close().doubleValue(), 1e-9);
    }

    @Test
    void preFirstFactorPointUsesBaselineOne() {
        LocalDate day = LocalDate.parse("2026-11-03");
        LocalDate earlier = day.minusDays(10);
        barWriter.upsert(List.of(bar(earlier, "10"), bar(day, "12")),
            "600519", Market.CN, KlinePeriod.DAILY);
        adjWriter.save("600519", Market.CN, List.of(new FactorPoint(day, 1.2)));

        var adjusted = reader.query("600519", Market.CN, KlinePeriod.DAILY, earlier, day);
        assertEquals(10 * (1.0 / 1.2), adjusted.getFirst().close().doubleValue(), 1e-9,
            "首个因子点之前应按累计因子 1.0 处理");
        assertEquals(12.0, adjusted.getLast().close().doubleValue(), 1e-9);
    }

    @Test
    void newAdjIngestDropsAllCachedFactors() {
        LocalDate day = LocalDate.parse("2026-11-03");
        LocalDate earlier = day.minusDays(10);
        barWriter.upsert(List.of(bar(earlier, "10"), bar(day, "12")),
            "600519", Market.CN, KlinePeriod.DAILY);
        adjWriter.save("600519", Market.CN, List.of(
            new FactorPoint(day.minusDays(20), 1.0),
            new FactorPoint(day, 1.2)));
        assertEquals(10 * (1.0 / 1.2),
            reader.query("600519", Market.CN, KlinePeriod.DAILY, earlier, day)
                .getFirst().close().doubleValue(), 1e-9);

        long ingest = versions.begin(CloudDatasets.ADJ_FACTOR, "test:switch", "switch");
        db.db().execute("INSERT INTO cloud_adj_factor(code, market, d, factor, ingest_id) "
                + "VALUES (?, ?, ?, ?, ?)",
            "600519", Market.CN.name(), day.minusDays(20), 0.4, ingest);
        db.db().execute("INSERT INTO cloud_adj_factor(code, market, d, factor, ingest_id) "
                + "VALUES (?, ?, ?, ?, ?)",
            "600519", Market.CN.name(), day, 1.2, ingest);
        versions.promote(CloudDatasets.ADJ_FACTOR, ingest, "adj-switch");

        assertEquals(10 * (0.4 / 1.2),
            reader.query("600519", Market.CN, KlinePeriod.DAILY, earlier, day)
                .getFirst().close().doubleValue(), 1e-9);
        assertEquals(1, factors.size(), "换 ingest 后旧缓存整体失效");
    }

    @Test
    void singleStockSeriesIndexExists() {
        var present = db.db().query("SELECT 1 AS present FROM pg_indexes "
                + "WHERE schemaname = current_schema() AND indexname = ?",
            "idx_cloud_bars_code_series").one(Row.class).isPresent();
        assertTrue(present, "单股序列索引缺失，回测取历史 K 线会退化为跨截面索引");
    }

    private static com.jujin.agent.storage.KLineBar bar(LocalDate date, String close) {
        return com.jujin.agent.cloud.CloudTestBars.bar(date, close);
    }
}
