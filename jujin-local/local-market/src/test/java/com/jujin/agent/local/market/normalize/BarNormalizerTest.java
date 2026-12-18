package com.jujin.agent.local.market.normalize;

import com.jujin.agent.storage.MarketTime;

import com.jujin.agent.market.spi.SourceDescriptor;
import com.jujin.agent.storage.KLineBar;
import com.jujin.agent.storage.Market;
import com.jujin.agent.storage.model.KlinePeriod;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** 归一化层：单位、口径、OHLC 合法性、重复日期。 */
class BarNormalizerTest {

    private static SourceDescriptor desc(SourceDescriptor.PriceAdjustment adj,
                                          SourceDescriptor.VolumeUnit vol,
                                          SourceDescriptor.AmountUnit amt) {
        return new SourceDescriptor("src", SourceDescriptor.Mode.LIVE,
            SourceDescriptor.AsOfMode.NONE, SourceDescriptor.CostTier.FREE,
            java.util.Set.of(Market.CN), adj, vol, amt, "CNY", null, "");
    }

    private static KLineBar bar(String date, String o, String h, String l, String c,
                                long volume, String amount) {
        return new KLineBar() {
            @Override public LocalDate date() { return LocalDate.parse(date); }
            @Override public BigDecimal open() { return new BigDecimal(o); }
            @Override public BigDecimal high() { return new BigDecimal(h); }
            @Override public BigDecimal low() { return new BigDecimal(l); }
            @Override public BigDecimal close() { return new BigDecimal(c); }
            @Override public long volume() { return volume; }
            @Override public BigDecimal amount() { return new BigDecimal(amount); }
        };
    }

    @Test
    void convertsSharesToLotsAndYuanToWan() {
        // mid=(11+9)/2=10 → 12,300 股 × 10 元 = 123,000 元（r≈1，与声明一致）
        var out = BarNormalizer.normalize(
            desc(SourceDescriptor.PriceAdjustment.RAW,
                SourceDescriptor.VolumeUnit.SHARES, SourceDescriptor.AmountUnit.YUAN),
            "600519", Market.CN, KlinePeriod.DAILY,
            List.of(bar("2024-01-02", "10", "11", "9", "10.5", 12_300, "123000")),
            "src", Instant.now(), null);

        assertEquals(1, out.size());
        assertEquals(123, out.get(0).volumeLots(), "股 → 手（÷100）");
        assertEquals(0, new BigDecimal("12.3").compareTo(out.get(0).amountWan()),
            "元 → 万元（÷10000）");
        assertEquals("CNY", out.get(0).currency());
        assertEquals(KlinePeriod.DAILY, out.get(0).period());
    }

    @Test
    void keepsLotsAndWanAsIs() {
        var out = BarNormalizer.normalize(
            desc(SourceDescriptor.PriceAdjustment.RAW,
                SourceDescriptor.VolumeUnit.LOTS, SourceDescriptor.AmountUnit.WAN),
            "600519", Market.CN, KlinePeriod.DAILY,
            List.of(bar("2024-01-02", "10", "11", "9", "10.5", 42, "99.5")),
            "src", Instant.now(), null);
        assertEquals(42, out.get(0).volumeLots());
        assertEquals(0, new BigDecimal("99.5").compareTo(out.get(0).amountWan()));
    }

    @Test
    void rejectsNonRawPriceAdjustment() {
        var ex = assertThrows(IllegalArgumentException.class, () -> BarNormalizer.normalize(
            desc(SourceDescriptor.PriceAdjustment.QFQ,
                SourceDescriptor.VolumeUnit.LOTS, SourceDescriptor.AmountUnit.YUAN),
            "600519", Market.CN, KlinePeriod.DAILY,
            List.of(bar("2024-01-02", "10", "11", "9", "10.5", 1, "1")),
            "src", Instant.now(), null));
        assertTrue(ex.getMessage().contains("RAW"), ex.getMessage());
    }

    @Test
    void rejectsMissingUnits() {
        var d = new SourceDescriptor("src", SourceDescriptor.Mode.LIVE,
            SourceDescriptor.AsOfMode.NONE, SourceDescriptor.CostTier.FREE,
            java.util.Set.of(Market.CN), SourceDescriptor.PriceAdjustment.RAW, null, null,
            null, null, "");
        assertThrows(IllegalArgumentException.class, () -> BarNormalizer.normalize(
            d, "600519", Market.CN, KlinePeriod.DAILY,
            List.of(bar("2024-01-02", "10", "11", "9", "10.5", 1, "1")),
            "src", Instant.now(), null));
    }

    @Test
    void rejectsIllegalOhlcAndVolumes() {
        var d = desc(SourceDescriptor.PriceAdjustment.RAW,
            SourceDescriptor.VolumeUnit.LOTS, SourceDescriptor.AmountUnit.WAN);
        assertThrows(IllegalArgumentException.class, () -> BarNormalizer.normalize(
            d, "600519", Market.CN, KlinePeriod.DAILY,
            List.of(bar("2024-01-02", "10", "9", "11", "10.5", 1, "1")),
            "src", Instant.now(), null), "high < low 应拒绝");
        assertThrows(IllegalArgumentException.class, () -> BarNormalizer.normalize(
            d, "600519", Market.CN, KlinePeriod.DAILY,
            List.of(bar("2024-01-02", "10", "11", "9", "10.5", -1, "1")),
            "src", Instant.now(), null), "负成交量应拒绝");
        assertThrows(IllegalArgumentException.class, () -> BarNormalizer.normalize(
            d, "600519", Market.CN, KlinePeriod.DAILY,
            List.of(bar("2024-01-02", "0", "11", "9", "10.5", 1, "1")),
            "src", Instant.now(), null), "价格 <= 0 应拒绝");
    }

    @Test
    void dropsFutureBarsInsteadOfRejectingBatch() {
        var d = desc(SourceDescriptor.PriceAdjustment.RAW,
            SourceDescriptor.VolumeUnit.LOTS, SourceDescriptor.AmountUnit.WAN);
        var tomorrow = MarketTime.today().plusDays(1).toString();
        var out = BarNormalizer.normalize(d, "600519", Market.CN, KlinePeriod.DAILY,
            List.of(bar("2024-01-02", "10", "11", "9", "10", 1, "1"),
                bar(tomorrow, "10", "11", "9", "10", 1, "1")),
            "src", Instant.now(), null);
        assertEquals(1, out.size(), "未来 bar 丢弃，合法 bar 保留");
    }

    /** 声明「手」但上游返回「股」（历史 688 行问题）：按成交额反推，确定性 ÷100。 */
    @Test
    void correctsSharesReturnedUnderLotsDeclaration() {
        var d = desc(SourceDescriptor.PriceAdjustment.RAW,
            SourceDescriptor.VolumeUnit.LOTS, SourceDescriptor.AmountUnit.YUAN);
        // mid=(11+9)/2=10；v=12,300 股、amt=123,000 元 → r≈1 → 判为股
        var out = BarNormalizer.normalize(d, "688011", Market.CN, KlinePeriod.DAILY,
            List.of(bar("2024-01-02", "10", "11", "9", "10.5", 12_300, "123000")),
            "src", Instant.now(), null);
        assertEquals(123, out.get(0).volumeLots(), "股 → 手（÷100）");
        assertEquals(0, new BigDecimal("12.3").compareTo(out.get(0).amountWan()));
    }

    /** 声明「手」且成交额也确认是手（r≈100）：保持不动。 */
    @Test
    void keepsLotsWhenAmountConfirms() {
        var d = desc(SourceDescriptor.PriceAdjustment.RAW,
            SourceDescriptor.VolumeUnit.LOTS, SourceDescriptor.AmountUnit.YUAN);
        // v=123 手、amt=123,000 元 → r≈100
        var out = BarNormalizer.normalize(d, "600519", Market.CN, KlinePeriod.DAILY,
            List.of(bar("2024-01-02", "10", "11", "9", "10.5", 123, "123000")),
            "src", Instant.now(), null);
        assertEquals(123, out.get(0).volumeLots());
    }

    /** 比例不在任何可识别量级带内：按声明保留（只告警，不猜）。 */
    @Test
    void keepsDeclaredUnitWhenRatioUnrecognizable() {
        var d = desc(SourceDescriptor.PriceAdjustment.RAW,
            SourceDescriptor.VolumeUnit.LOTS, SourceDescriptor.AmountUnit.YUAN);
        var out = BarNormalizer.normalize(d, "600519", Market.CN, KlinePeriod.DAILY,
            List.of(bar("2024-01-02", "10", "11", "9", "10.5", 100, "10000000")),
            "src", Instant.now(), null);
        assertEquals(100, out.get(0).volumeLots(), "无法确认时不得静默改单位");
        assertEquals(0, new BigDecimal("1000").compareTo(out.get(0).amountWan()));
    }

    @Test
    void dedupesSameDateKeepingLast() {
        var d = desc(SourceDescriptor.PriceAdjustment.RAW,
            SourceDescriptor.VolumeUnit.LOTS, SourceDescriptor.AmountUnit.WAN);
        var out = BarNormalizer.normalize(d, "600519", Market.CN, KlinePeriod.DAILY,
            List.of(bar("2024-01-02", "10", "11", "9", "10", 1, "1"),
                bar("2024-01-02", "20", "21", "19", "20", 2, "2")),
            "src", Instant.now(), null);
        assertEquals(1, out.size());
        assertEquals(0, new BigDecimal("20").compareTo(out.get(0).close()), "同日保留靠后一条");
    }
}
