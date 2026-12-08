package com.jujin.agent.local.market.derive;

import com.jujin.agent.storage.Market;

import com.jujin.agent.storage.KLineBar;

import com.jujin.agent.local.market.derive.KLineAmountEnricher;

import com.jujin.agent.local.market.client.KLineAmountSource;

import com.jujin.agent.local.market.client.EastMoneyKLineAmountClient;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** 字段级源组合（方案 A）：腾讯 OHLCV + 东财真实成交额。 */
class KLineAmountEnricherTest {

    private record Bar(LocalDate date, BigDecimal open, BigDecimal high, BigDecimal low,
                       BigDecimal close, long volume) implements KLineBar {
        @Override public BigDecimal amount() {
            // 模拟腾讯 VWAP 估算：open×high×low×close 均方 × volume×100
            return close.multiply(BigDecimal.valueOf(volume * 100));
        }
    }

    private static List<KLineBar> bars(int days) {
        return java.util.stream.IntStream.range(0, days).mapToObj(i ->
            new Bar(LocalDate.of(2026, 8, 1).plusDays(i),
                BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ONE, 100))
            .collect(java.util.stream.Collectors.toList());
    }

    @Test
    void secidMapsCorrectly() {
        assertEquals("1.600519", EastMoneyKLineAmountClient.secid("600519"));
        assertEquals("1.688041", EastMoneyKLineAmountClient.secid("688041"));
        assertEquals("1.689009", EastMoneyKLineAmountClient.secid("689009"));
        assertEquals("0.000001", EastMoneyKLineAmountClient.secid("000001"));
        assertEquals("0.300750", EastMoneyKLineAmountClient.secid("300750"));
        assertEquals("0.400001", EastMoneyKLineAmountClient.secid("400001"));
        assertEquals("0.830000", EastMoneyKLineAmountClient.secid("830000"));
    }

    @Test
    void enrichFillsRealAmountInRecentWindow() {
        KLineAmountSource source = (code, s, e) -> Map.of(
            LocalDate.of(2026, 8, 20), new BigDecimal("100000"),
            LocalDate.of(2026, 8, 21), new BigDecimal("200000"),
            LocalDate.of(2026, 8, 22), new BigDecimal("300000"));
        var enricher = new KLineAmountEnricher(source);
        var enriched = enricher.enrich("600519", Market.CN, bars(30));

        // 有东财记录的两天：真实 amount 覆盖估算
        assertEquals(0, new BigDecimal("200000").compareTo(enriched.get(20).amount()));
        assertEquals(0, new BigDecimal("300000").compareTo(enriched.get(21).amount()));
        // 无东财记录的历史日：保留原估算（腾讯 VWAP 值）
        assertTrue(enriched.get(0).amount().signum() > 0);
        assertEquals(30, enriched.size());
    }

    @Test
    void enrichFallsBackWhenEastMoneyUnavailable() {
        KLineAmountSource source = (code, s, e) -> Map.of();   // CDN 拦截 → 空
        var enricher = new KLineAmountEnricher(source);
        var enriched = enricher.enrich("600519", Market.CN, bars(30));
        assertEquals(30, enriched.size());
        // 全部保留估算 amount（腾讯 VWAP）
        assertTrue(enriched.stream().allMatch(b -> b.amount().signum() > 0));
    }

    @Test
    void parseExtractsAmountByPosition() {
        var client = new EastMoneyKLineAmountClient();
        var body = "{\"data\":{\"klines\":["
            + "\"2026-08-21,1291.50,1272.83,1291.50,1272.01,33472,4278311022.00\","
            + "\"2026-08-20,1299.80,1291.50,1306.88,1291.00,25332,3290750000.00\"]}}";
        var m = client.parse(body);
        assertEquals(2, m.size());
        assertEquals(0, new BigDecimal("4278311022").compareTo(m.get(LocalDate.of(2026, 8, 21))));
        assertEquals(0, new BigDecimal("3290750000").compareTo(m.get(LocalDate.of(2026, 8, 20))));
        // 解析异常的行静默跳过
        var bad = client.parse("{\"data\":{\"klines\":[\"2026-08-21,1291.50,xxx\",\"garbage\"]}}");
        assertTrue(bad.isEmpty());
    }

    @Test
    void barWithAmountDelegatesOhlcv() {
        var bar = new Bar(LocalDate.of(2026, 8, 21), new BigDecimal("1.1"),
            new BigDecimal("1.3"), new BigDecimal("1.0"), new BigDecimal("1.2"), 500);
        var wrapped = new KLineAmountEnricher.BarWithAmount(bar, new BigDecimal("99999"));
        assertEquals(LocalDate.of(2026, 8, 21), wrapped.date());
        assertEquals(0, new BigDecimal("1.1").compareTo(wrapped.open()));
        assertEquals(0, new BigDecimal("1.3").compareTo(wrapped.high()));
        assertEquals(0, new BigDecimal("1.0").compareTo(wrapped.low()));
        assertEquals(0, new BigDecimal("1.2").compareTo(wrapped.close()));
        assertEquals(500, wrapped.volume());
        assertEquals(0, new BigDecimal("99999").compareTo(wrapped.amount()));
    }
}
