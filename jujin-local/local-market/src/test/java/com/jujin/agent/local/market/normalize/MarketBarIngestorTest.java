package com.jujin.agent.local.market.normalize;

import com.jujin.agent.market.spi.SourceDescriptor;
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
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/** 唯一写库入口：CN-only、声明校验、归一化后落库。 */
class MarketBarIngestorTest {

    @TempDir Path dir;

    private static SourceDescriptor descriptor(Set<Market> writeBack,
                                               SourceDescriptor.PriceAdjustment adj) {
        return new SourceDescriptor("tencent-fq-kline", SourceDescriptor.Mode.LIVE,
            SourceDescriptor.AsOfMode.STORAGE, SourceDescriptor.CostTier.FREE,
            writeBack, adj, SourceDescriptor.VolumeUnit.LOTS,
            SourceDescriptor.AmountUnit.YUAN, "CNY", null, "");
    }

    private static KLineBar bar(String date, long volumeLots, String amountYuan) {
        return new KLineBar() {
            @Override public LocalDate date() { return LocalDate.parse(date); }
            @Override public BigDecimal open() { return new BigDecimal("10"); }
            @Override public BigDecimal high() { return new BigDecimal("11"); }
            @Override public BigDecimal low() { return new BigDecimal("9"); }
            @Override public BigDecimal close() { return new BigDecimal("10.5"); }
            @Override public long volume() { return volumeLots; }
            @Override public BigDecimal amount() { return new BigDecimal(amountYuan); }
        };
    }

    @Test
    void writesCnBarsAfterNormalization() {
        var store = new KlineStore(dir);
        var ingestor = new MarketBarIngestor(store);
        var total = ingestor.ingest(descriptor(Set.of(Market.CN),
                SourceDescriptor.PriceAdjustment.RAW),
            "600519", Market.CN, KlinePeriod.DAILY,
            List.of(bar("2024-01-02", 100, "10000000")), "tencent-fq", null, null);

        assertEquals(1, total);
        var bars = store.queryRaw("600519", Market.CN, KlinePeriod.DAILY,
            LocalDate.of(2024, 1, 1), LocalDate.of(2024, 1, 5));
        assertEquals(1, bars.size());
        assertEquals(100, bars.get(0).volume(), "成交量保持手");
        assertEquals(0, new BigDecimal("1000").compareTo(bars.get(0).amount()),
            "成交额由元变万元（1000 万元）");
    }

    @Test
    void rejectsNonCnWrites() {
        var store = new KlineStore(dir);
        var ingestor = new MarketBarIngestor(store);
        var ex = assertThrows(IllegalArgumentException.class, () -> ingestor.ingest(
            descriptor(Set.of(Market.US), SourceDescriptor.PriceAdjustment.RAW),
            "AAPL", Market.US, KlinePeriod.DAILY,
            List.of(bar("2024-01-02", 1, "1")), "sina", null, null));
        assertTrue(ex.getMessage().contains("只允许 CN"), ex.getMessage());
    }

    @Test
    void rejectsSourceWithoutWriteBackDeclaration() {
        var store = new KlineStore(dir);
        var ingestor = new MarketBarIngestor(store);
        assertThrows(IllegalArgumentException.class, () -> ingestor.ingest(
            descriptor(Set.of(), SourceDescriptor.PriceAdjustment.RAW),
            "600519", Market.CN, KlinePeriod.DAILY,
            List.of(bar("2024-01-02", 1, "1")), "src", null, null));
    }

    @Test
    void ingestIndexWritesIndexRowsInWan() {
        var store = new KlineStore(dir);
        var ingestor = new MarketBarIngestor(store);
        ingestor.ingestIndex(descriptor(Set.of(Market.CN), SourceDescriptor.PriceAdjustment.RAW),
            "000300", Market.CN, KlinePeriod.DAILY,
            List.of(bar("2024-01-02", 100, "10000000")), "tencent-index", null, null);

        var indexBars = store.queryIndex("000300", Market.CN, KlinePeriod.DAILY,
            LocalDate.of(2024, 1, 1), LocalDate.of(2024, 1, 5));
        assertEquals(1, indexBars.size(), "指数行应写入 is_index=1");
        assertEquals(0, new BigDecimal("1000").compareTo(indexBars.get(0).amount()),
            "指数成交额同样由元转万元");
        assertTrue(store.queryRaw("000300", Market.CN, KlinePeriod.DAILY,
            LocalDate.of(2024, 1, 1), LocalDate.of(2024, 1, 5)).isEmpty(),
            "指数不得落进个股行集");
    }

    @Test
    void ingestDerivedDoesNotConvertAgain() {
        var store = new KlineStore(dir);
        var ingestor = new MarketBarIngestor(store);
        // 已标准化的周线：volume=50 手、amount=1200 万元
        ingestor.ingestDerived("period-rebuild", "600519", Market.CN, KlinePeriod.WEEKLY,
            List.of(new KLineBar() {
                @Override public LocalDate date() { return LocalDate.of(2024, 1, 5); }
                @Override public BigDecimal open() { return BigDecimal.TEN; }
                @Override public BigDecimal high() { return BigDecimal.valueOf(11); }
                @Override public BigDecimal low() { return BigDecimal.valueOf(9); }
                @Override public BigDecimal close() { return BigDecimal.TEN; }
                @Override public long volume() { return 50; }
                @Override public BigDecimal amount() { return BigDecimal.valueOf(1200); }
            }), null, null);

        var bars = store.queryRaw("600519", Market.CN, KlinePeriod.WEEKLY,
            LocalDate.of(2024, 1, 1), LocalDate.of(2024, 1, 10));
        assertEquals(1, bars.size());
        assertEquals(50, bars.get(0).volume(), "派生成交量不再次除 100");
        assertEquals(0, new BigDecimal("1200").compareTo(bars.get(0).amount()),
            "派生成交额不再次除 10000");
    }

    @Test
    void rejectsNonRawSource() {
        var store = new KlineStore(dir);
        var ingestor = new MarketBarIngestor(store);
        assertThrows(IllegalArgumentException.class, () -> ingestor.ingest(
            descriptor(Set.of(Market.CN), SourceDescriptor.PriceAdjustment.QFQ),
            "600519", Market.CN, KlinePeriod.DAILY,
            List.of(bar("2024-01-02", 1, "1")), "src", null, null));
    }
}
