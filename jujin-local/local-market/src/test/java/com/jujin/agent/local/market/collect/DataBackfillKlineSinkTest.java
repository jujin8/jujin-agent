package com.jujin.agent.local.market.collect;

import com.jujin.agent.local.market.normalize.MarketBarIngestor;
import com.jujin.agent.storage.KLineBar;
import com.jujin.agent.storage.Market;
import com.jujin.agent.local.storage.db.KlineStore;
import com.jujin.agent.storage.model.KlinePeriod;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.math.BigDecimal;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 回填深拉 sink 必须经 MarketBarIngestor：Tencent RAW/LOTS/YUAN → 手/万元。
 * 回归：V101 后如果 sink 直写 KlineStore，会把元金额写进万元库（错 1e4）。
 */
class DataBackfillKlineSinkTest {

    @TempDir Path dir;

    private static KLineBar rawBar(String date, long lots, String amountYuan) {
        return new KLineBar() {
            @Override public LocalDate date() { return LocalDate.parse(date); }
            @Override public BigDecimal open() { return BigDecimal.TEN; }
            @Override public BigDecimal high() { return BigDecimal.valueOf(11); }
            @Override public BigDecimal low() { return BigDecimal.valueOf(9); }
            @Override public BigDecimal close() { return BigDecimal.TEN; }
            @Override public long volume() { return lots; }
            @Override public BigDecimal amount() { return new BigDecimal(amountYuan); }
        };
    }

    @Test
    void sinkNormalizesYuanToWanAndKeepsLots() throws Exception {
        var store = new KlineStore(dir);
        var service = new DataBackfillService(dir, null, null,
            new MarketBarIngestor(store), null, null, null, null, null, null, null,
            null, null, null, null, null, null, null);

        service.klineSink().upsert("600519", List.of(rawBar("2024-01-02", 100, "10000000")));

        var bars = store.queryRaw("600519", Market.CN, KlinePeriod.DAILY,
            LocalDate.of(2024, 1, 1), LocalDate.of(2024, 1, 5));
        assertEquals(1, bars.size());
        assertEquals(100, bars.get(0).volume(), "成交量保持手");
        assertEquals(0, new BigDecimal("1000").compareTo(bars.get(0).amount()),
            "成交额由元转为万元");
    }

    @Test
    void emptyBarsAreNoOp() throws Exception {
        var store = new KlineStore(dir);
        var service = new DataBackfillService(dir, null, null,
            new MarketBarIngestor(store), null, null, null, null, null, null, null,
            null, null, null, null, null, null, null);

        service.klineSink().upsert("600519", List.of());

        assertTrue(store.queryRaw("600519", Market.CN, KlinePeriod.DAILY,
            LocalDate.of(2024, 1, 1), LocalDate.of(2024, 1, 5)).isEmpty());
    }
}
