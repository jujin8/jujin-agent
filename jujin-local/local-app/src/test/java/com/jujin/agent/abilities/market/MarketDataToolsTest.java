package com.jujin.agent.abilities.market;

import com.jujin.agent.local.storage.account.FileAlertStore;

import com.jujin.agent.account.service.AlertService;
import com.jujin.agent.market.model.GlobalQuote;
import com.jujin.agent.market.port.LatestQuotePort;
import com.jujin.agent.runtime.core.ToolStatus;
import com.jujin.agent.runtime.tool.AbilityContext;
import com.jujin.agent.runtime.tool.ToolRegistry;
import com.jujin.agent.storage.AccountContext;
import com.jujin.agent.storage.KLineBar;
import com.jujin.agent.storage.StockIdentity;
import com.jujin.agent.storage.Market;
import com.jujin.agent.local.storage.db.KlineStore;
import com.jujin.agent.storage.model.KlinePeriod;
import com.jujin.agent.storage.port.FundamentalPort;
import com.jujin.agent.storage.port.KlineReadPort;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.math.BigDecimal;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 行情/财报/预警工具的行为层（全部离线：K 线、财报、预警都用 fake/临时目录）。
 *
 * <p>钉住四类语义：
 * <ul>
 *   <li>前复权/原始价走**不同**端口方法，空区间与停牌必须明说；</li>
 *   <li>财报多期可读、空数据明说、0 值不得被说成"真实为 0"；</li>
 *   <li>预警增/查/删、重复不重复建、账户隔离、无账户直接拒绝；</li>
 *   <li>所有输入错误在进数据层之前被拒。</li>
 * </ul>
 */
class MarketDataToolsTest {

    // ── fakes ───────────────────────────────────────────────

    static final class FakeKlines implements KlineReadPort {
        List<KLineBar> bars = List.of();
        LocalDate latest;
        java.util.Map<String, List<KLineBar>> indexBars = new java.util.HashMap<>();
        java.util.Map<String, LocalDate> latestByCode = new java.util.HashMap<>();
        int qfqCalls;
        int rawCalls;
        KlinePeriod lastPeriod;
        LocalDate lastFrom;
        LocalDate lastTo;

        @Override public List<KLineBar> query(String code, Market market, KlinePeriod period,
                                              LocalDate from, LocalDate to) {
            qfqCalls++;
            lastPeriod = period;
            lastFrom = from;
            lastTo = to;
            return bars;
        }

        @Override public List<KLineBar> queryRaw(String code, Market market, KlinePeriod period,
                                                 LocalDate from, LocalDate to) {
            rawCalls++;
            lastPeriod = period;
            lastFrom = from;
            lastTo = to;
            return bars;
        }

        @Override public List<KLineBar> queryIndex(String code, Market market, KlinePeriod period,
                                                   LocalDate from, LocalDate to) {
            return indexBars.getOrDefault(code, List.of());
        }

        @Override public Optional<LocalDate> latestDate(String code, Market market, KlinePeriod period) {
            return Optional.ofNullable(latestByCode.getOrDefault(code, latest));
        }

        @Override public Optional<LocalDate> earliestDate(String code, Market market, KlinePeriod period) {
            return bars.isEmpty() ? Optional.empty() : Optional.of(bars.get(0).date());
        }

        @Override public long count(String code, Market market, KlinePeriod period) {
            return bars.size();
        }
    }

    static final class FakeFundamentals implements FundamentalPort {
        List<String> rows = List.of();
        int lastMaxQuarters;
        int lastLag;
        LocalDate lastAsOf;

        @Override public List<String> queryHistory(String code, LocalDate asOf, int publishLagDays,
                                                   int maxQuarters) {
            lastAsOf = asOf;
            lastLag = publishLagDays;
            lastMaxQuarters = maxQuarters;
            return rows;
        }
    }

    private static KLineBar bar(LocalDate date, String close) {
        return new KlineStore.Bar(date, new BigDecimal(close), new BigDecimal(close),
            new BigDecimal(close), new BigDecimal(close), 1234L, new BigDecimal("5678.9"));
    }

    private static MarketAbility ability(FakeKlines klines, FakeFundamentals fundamentals,
                                         AlertService alerts) {
        return new MarketAbility(null, null, null, null, klines, fundamentals, alerts);
    }

    private static ToolRegistry registry(MarketAbility ability) {
        return new ToolRegistry().registerAll(ability.toolsFor(AbilityContext.local("CN")));
    }

    @Test
    void getQuotesReadsThroughLatestQuotePort() {
        var expected = GlobalQuote.builder(StockIdentity.of("600519", Market.CN))
            .name("贵州茅台").curPrice(new java.math.BigDecimal("1500.00")).build();
        var port = new LatestQuotePort() {
            @Override public GlobalQuote latest(StockIdentity stock) { return expected; }
            @Override public Map<String, GlobalQuote> latestBatch(List<String> codes, Market market) {
                return Map.of();
            }
        };
        var ability = new MarketAbility(port, null, null, null);
        var result = registry(ability).invoke("get_quotes", Map.of("code", "600519"));
        assertEquals(ToolStatus.OK, result.status(), result.text());
        assertTrue(result.text().contains("贵州茅台"), result.text());
        assertTrue(result.text().contains("1500.00"), result.text());
    }

    @Test
    void quoteRendersTtmPeAndCurrentMarketCap() {
        var expected = GlobalQuote.builder(StockIdentity.of("300750", Market.CN))
            .name("宁德时代").curPrice(new BigDecimal("199.58"))
            .open(new BigDecimal("199.00")).high(new BigDecimal("202.35"))
            .low(new BigDecimal("197.66")).lastClose(new BigDecimal("201.25"))
            .amount(new BigDecimal("791447")).volume(291950)
            .pe(new BigDecimal("10.53")).peTtm(new BigDecimal("10.43"))
            .pb(new BigDecimal("2.39")).totalValue(new BigDecimal("9338"))
            .timestamp(Instant.parse("2026-12-09T12:00:00Z"))
            .build();
        var port = new LatestQuotePort() {
            @Override public GlobalQuote latest(StockIdentity stock) { return expected; }
            @Override public Map<String, GlobalQuote> latestBatch(List<String> codes, Market market) {
                return Map.of();
            }
        };
        var r = registry(new MarketAbility(port, null, null, null))
            .invoke("get_quotes", Map.of("code", "300750"));
        assertEquals(ToolStatus.OK, r.status(), r.text());
        assertTrue(r.text().contains("PE(TTM)：10.43"), r.text());
        assertTrue(r.text().contains("静态PE：10.53"), r.text());
        assertTrue(r.text().contains("TTM EPS：19.14"), r.text());
        assertTrue(r.text().contains("总市值：9338 亿"), r.text());
        assertTrue(r.text().contains("数据时间：2026-12-09 20:00"), r.text());
    }

    @Test
    void priceHistorySummarizesExactWindowsAndHighVsHighClose(@TempDir Path home) {
        var k = new FakeKlines();
        var start = LocalDate.of(2026, 1, 1);
        var bars = new ArrayList<KLineBar>();
        for (int i = 0; i < 70; i++) {
            var d = start.plusDays(i);
            var close = new BigDecimal(100 + i);
            bars.add(new KlineStore.Bar(d, close, close.add(BigDecimal.TEN),
                close.subtract(BigDecimal.TEN), close, 1000L, new BigDecimal("1000")));
        }
        k.bars = bars;
        k.latest = bars.get(bars.size() - 1).date();

        var r = registry(ability(k, new FakeFundamentals(),
            new AlertService(new FileAlertStore(home))))
            .invoke("get_price_history", Map.of("code", "600519", "limit", 5));

        assertEquals(ToolStatus.OK, r.status(), r.text());
        assertTrue(r.text().contains("近60交易日"), r.text());
        assertTrue(r.text().contains("区间最高价"), r.text());
        assertTrue(r.text().contains("最高收盘"), r.text());
    }

    @Test
    void priceHistoryDrawdownUsesPeakBeforeTroughAndSeparatePriceBases(@TempDir Path home) {
        var k = new FakeKlines();
        var d1 = LocalDate.of(2026, 1, 2);
        var d2 = LocalDate.of(2026, 1, 5);
        var d3 = LocalDate.of(2026, 1, 6);
        k.bars = List.of(
            new KlineStore.Bar(d1, new BigDecimal("100"), new BigDecimal("110"),
                new BigDecimal("99"), new BigDecimal("105"), 1000L, new BigDecimal("100")),
            new KlineStore.Bar(d2, new BigDecimal("90"), new BigDecimal("100"),
                new BigDecimal("90"), new BigDecimal("80"), 1000L, new BigDecimal("100")),
            new KlineStore.Bar(d3, new BigDecimal("85"), new BigDecimal("95"),
                new BigDecimal("85"), new BigDecimal("85"), 1000L, new BigDecimal("100")));
        k.latest = d3;

        var r = registry(ability(k, new FakeFundamentals(),
            new AlertService(new FileAlertStore(home))))
            .invoke("get_price_history", Map.of("code", "600519"));

        assertEquals(ToolStatus.OK, r.status(), r.text());
        assertTrue(r.text().contains("最大回撤：盘中 -22.7%"), r.text());
        assertTrue(r.text().contains("收盘 -23.8%"), r.text());
        assertTrue(r.text().contains("当前收盘 85"), r.text());
        assertTrue(r.text().contains("较区间最高价 -22.7%"), r.text());
        assertTrue(r.text().contains("较最高收盘 -19.0%"), r.text());
    }

    @Test
    void recentHistoricalRangeDoesNotCompareOldCloseWithTodaysQuote(@TempDir Path home) {
        var today = java.time.Instant.now().atZone(java.time.ZoneId.of("Asia/Shanghai")).toLocalDate();
        var historicalDate = today.minusDays(3);
        var k = new FakeKlines();
        k.bars = List.of(new KlineStore.Bar(historicalDate, new BigDecimal("100"),
            new BigDecimal("105"), new BigDecimal("95"), new BigDecimal("102"),
            1000L, new BigDecimal("100")));
        k.latest = historicalDate;
        var q = GlobalQuote.builder(StockIdentity.of("600519", Market.CN))
            .name("贵州茅台").curPrice(new BigDecimal("110"))
            .lastClose(new BigDecimal("108")).timestamp(java.time.Instant.now()).build();
        var quotes = new LatestQuotePort() {
            @Override public GlobalQuote latest(StockIdentity stock) { return q; }
            @Override public Map<String, GlobalQuote> latestBatch(List<String> codes, Market market) {
                return Map.of();
            }
        };
        var ability = new MarketAbility(quotes, null, null, null, k,
            new FakeFundamentals(), new AlertService(new FileAlertStore(home)));
        var r = registry(ability).invoke("get_price_history",
            Map.of("code", "600519", "from", historicalDate.toString(),
                "to", historicalDate.toString()));

        assertEquals(ToolStatus.OK, r.status(), r.text());
        assertFalse(r.text().contains("上一交易日日线收盘"),
            "三日前的历史 K 线不得与今天的昨收快照做 mismatch 比较");
    }

    @Test
    void priceHistoryOverlaysTodayBarWithQuoteSnapshot(@TempDir Path home) {
        var now = Instant.now();
        var today = now.atZone(java.time.ZoneId.of("Asia/Shanghai")).toLocalDate();
        var k = new FakeKlines();
        k.bars = List.of(
            new KlineStore.Bar(today.minusDays(1), new BigDecimal("201.25"),
                new BigDecimal("202"), new BigDecimal("201"), new BigDecimal("201.25"),
                1000L, new BigDecimal("100")),
            new KlineStore.Bar(today, new BigDecimal("199"), new BigDecimal("202.28"),
                new BigDecimal("197.66"), new BigDecimal("201.45"), 291950L,
                new BigDecimal("584381.9")));
        k.latest = today;
        var q = GlobalQuote.builder(StockIdentity.of("300750", Market.CN))
            .name("宁德时代").curPrice(new BigDecimal("199.58"))
            .open(new BigDecimal("199.00")).high(new BigDecimal("202.35"))
            .low(new BigDecimal("197.66")).amount(new BigDecimal("791447"))
            .volume(291950).timestamp(now).build();
        var quotes = new LatestQuotePort() {
            @Override public GlobalQuote latest(StockIdentity stock) { return q; }
            @Override public Map<String, GlobalQuote> latestBatch(List<String> codes, Market market) {
                return Map.of();
            }
        };
        var ability = new MarketAbility(quotes, null, null, null, k,
            new FakeFundamentals(), new AlertService(new FileAlertStore(home)));
        var r = registry(ability).invoke("get_price_history",
            Map.of("code", "300750", "from", today.minusDays(1).toString(),
                "to", today.toString()));

        assertEquals(ToolStatus.OK, r.status(), r.text());
        assertTrue(r.text().contains("已用实时快照覆盖"), r.text());
        assertTrue(r.text().contains("199.58"), r.text());
        assertTrue(r.text().contains("79.14亿"), r.text());
    }

    @Test
    void partialQuoteSnapshotKeepsKlineClose(@TempDir Path home) {
        var now = Instant.now();
        var today = now.atZone(java.time.ZoneId.of("Asia/Shanghai")).toLocalDate();
        var k = new FakeKlines();
        k.bars = List.of(new KlineStore.Bar(today, new BigDecimal("199"),
            new BigDecimal("202.28"), new BigDecimal("197.66"),
            new BigDecimal("201.45"), 291950L, new BigDecimal("584381.9")));
        k.latest = today;
        var q = GlobalQuote.builder(StockIdentity.of("300750", Market.CN))
            .name("宁德时代")
            .open(new BigDecimal("199.00")).high(new BigDecimal("202.35"))
            .low(new BigDecimal("197.66")).amount(new BigDecimal("791447"))
            .volume(291950).timestamp(now).build();
        var quotes = new LatestQuotePort() {
            @Override public GlobalQuote latest(StockIdentity stock) { return q; }
            @Override public Map<String, GlobalQuote> latestBatch(List<String> codes, Market market) {
                return Map.of();
            }
        };

        var r = registry(new MarketAbility(quotes, null, null, null, k,
            new FakeFundamentals(), new AlertService(new FileAlertStore(home))))
            .invoke("get_price_history", Map.of("code", "300750",
                "from", today.toString(), "to", today.toString()));

        assertEquals(ToolStatus.OK, r.status(), r.text());
        assertTrue(r.text().contains("已用实时快照覆盖"), r.text());
        assertTrue(r.text().split("201.45", -1).length - 1 >= 2,
            "部分快照缺少现价时，覆盖 bar 仍应保留 K 线收盘价: " + r.text());
    }

    @Test
    void priceHistoryUsesShanghaiDateWhenQuoteTimestampIsMissing(@TempDir Path home) {
        var today = java.time.Instant.now().atZone(java.time.ZoneId.of("Asia/Shanghai")).toLocalDate();
        var k = new FakeKlines();
        k.bars = List.of(
            new KlineStore.Bar(today.minusDays(1), new BigDecimal("201.25"),
                new BigDecimal("202"), new BigDecimal("201"), new BigDecimal("201.25"),
                1000L, new BigDecimal("100")),
            new KlineStore.Bar(today, new BigDecimal("199"), new BigDecimal("202"),
                new BigDecimal("197"), new BigDecimal("200"), 1000L, new BigDecimal("100")));
        k.latest = today;
        var q = GlobalQuote.builder(StockIdentity.of("300750", Market.CN))
            .name("宁德时代").curPrice(new BigDecimal("201.45"))
            .open(new BigDecimal("199.00")).high(new BigDecimal("202.35"))
            .low(new BigDecimal("197.66")).amount(new BigDecimal("584381.9"))
            .volume(291950).timestamp(null).build();
        var quotes = new LatestQuotePort() {
            @Override public GlobalQuote latest(StockIdentity stock) { return q; }
            @Override public Map<String, GlobalQuote> latestBatch(List<String> codes, Market market) {
                return Map.of();
            }
        };
        var ability = new MarketAbility(quotes, null, null, null, k,
            new FakeFundamentals(), new AlertService(new FileAlertStore(home)));
        var r = registry(ability).invoke("get_price_history",
            Map.of("code", "300750", "from", today.minusDays(1).toString(),
                "to", today.toString()));

        assertEquals(ToolStatus.OK, r.status(), r.text());
        assertTrue(r.text().contains("已用实时快照覆盖"), r.text());
        assertTrue(r.text().contains("201.45"), r.text());
    }

    @Test
    void priceHistoryUsesNewYorkTradingDateForUsQuote() {
        // 用相对日期而不是写死 2026-12-11：latestQuoteCheck 只对最近 4 天的日线查快照，
        // 固定日期会让这条时间边界用例过几天就失效。
        var nyZone = java.time.ZoneId.of("America/New_York");
        var tradingDate = java.time.LocalDate.now(nyZone).minusDays(1);
        // 次日 02:00 UTC 在纽约仍是 tradingDate，但在上海已经是次日。
        var quoteInstant = tradingDate.plusDays(1).atTime(2, 0)
            .atZone(java.time.ZoneOffset.UTC).toInstant();
        var k = new FakeKlines();
        k.bars = List.of(new KlineStore.Bar(tradingDate,
            new BigDecimal("200"), new BigDecimal("202"), new BigDecimal("198"),
            new BigDecimal("200"), 1000L, new BigDecimal("100")));
        k.latest = tradingDate;
        var q = GlobalQuote.builder(StockIdentity.of("AAPL", Market.US))
            .name("Apple").curPrice(new BigDecimal("201.45"))
            .open(new BigDecimal("199.00")).high(new BigDecimal("202.35"))
            .low(new BigDecimal("197.66")).amount(new BigDecimal("584381.9"))
            .volume(291950)
            .timestamp(quoteInstant).build();
        var quotes = new LatestQuotePort() {
            @Override public GlobalQuote latest(StockIdentity stock) { return q; }
            @Override public Map<String, GlobalQuote> latestBatch(List<String> codes, Market market) {
                return Map.of();
            }
        };
        var ability = new MarketAbility(quotes, null, null, null, k,
            new FakeFundamentals(), null);
        var r = registry(ability).invoke("get_price_history",
            Map.of("code", "AAPL", "from", tradingDate.toString(), "to", tradingDate.toString()));

        assertEquals(ToolStatus.OK, r.status(), r.text());
        assertTrue(r.text().contains("已用实时快照覆盖"), r.text());
        assertTrue(r.text().contains("201.45"), r.text());
    }

    private static KLineBar indexBar(LocalDate date, String close, String amountWan) {
        return new KlineStore.Bar(date, new BigDecimal(close), new BigDecimal(close),
            new BigDecimal(close), new BigDecimal(close), 1000L, new BigDecimal(amountWan));
    }

    // ── get_price_history ───────────────────────────────────

    @Test
    void intradayDrawdownDoesNotAssumeHighPrecedesLowWithinSameOhlcBar(@TempDir Path home) {
        var d1 = LocalDate.of(2026, 1, 2);
        var d2 = LocalDate.of(2026, 1, 5);
        var k = new FakeKlines();
        k.bars = List.of(
            new KlineStore.Bar(d1, new BigDecimal("100"), new BigDecimal("120"),
                new BigDecimal("80"), new BigDecimal("110"), 1000L, new BigDecimal("100")),
            new KlineStore.Bar(d2, new BigDecimal("110"), new BigDecimal("115"),
                new BigDecimal("105"), new BigDecimal("112"), 1000L, new BigDecimal("100")));
        k.latest = d2;

        var r = registry(ability(k, new FakeFundamentals(),
            new AlertService(new FileAlertStore(home))))
            .invoke("get_price_history", Map.of("code", "600519"));

        assertEquals(ToolStatus.OK, r.status(), r.text());
        assertTrue(r.text().contains("盘中 -12.5%"), r.text());
        assertFalse(r.text().contains("盘中 -33.3%"),
            "同一根 OHLC 内 high/low 的先后未知，不能伪造 33.3% 回撤");
    }

    @Test
    void priceHistoryDefaultsToQfqAndRendersBars(@TempDir Path home) {
        var k = new FakeKlines();
        k.bars = List.of(bar(LocalDate.of(2026, 11, 19), "100.5"),
            bar(LocalDate.of(2026, 11, 20), "101.25"));
        k.latest = LocalDate.of(2026, 11, 20);

        var r = registry(ability(k, new FakeFundamentals(), new AlertService(new FileAlertStore(home))))
            .invoke("get_price_history", Map.of("code", "600519"));

        assertEquals(ToolStatus.OK, r.status(), r.text());
        assertTrue(r.text().contains("前复权"), r.text());
        assertTrue(r.text().contains("2026-11-20"), r.text());
        assertTrue(r.text().contains("101.25"), r.text());
        assertTrue(r.text().contains("成交量(手)"), r.text());
        assertTrue(r.text().contains("数据最新日期：2026-11-20"), r.text());
        assertEquals(1, k.qfqCalls);
        assertEquals(0, k.rawCalls, "默认不得走原始价");
        assertEquals(KlinePeriod.DAILY, k.lastPeriod);
    }

    @Test
    void priceHistoryRawUsesRawPort(@TempDir Path home) {
        var k = new FakeKlines();
        k.bars = List.of(bar(LocalDate.of(2026, 11, 20), "99"));
        k.latest = LocalDate.of(2026, 11, 20);

        var r = registry(ability(k, new FakeFundamentals(), new AlertService(new FileAlertStore(home))))
            .invoke("get_price_history", Map.of("code", "600519", "adjust", "raw",
                "period", "WEEKLY", "from", "2026-01-01", "to", "2026-11-20"));

        assertEquals(ToolStatus.OK, r.status(), r.text());
        assertTrue(r.text().contains("原始价"), r.text());
        assertEquals(0, k.qfqCalls);
        assertEquals(1, k.rawCalls);
        assertEquals(KlinePeriod.WEEKLY, k.lastPeriod);
        assertEquals(LocalDate.of(2026, 1, 1), k.lastFrom);
    }

    /** 停牌/未上市/区间无交易日：必须明说"没有"，并给出该标的现有数据最新日期。 */
    @Test
    void priceHistoryEmptyIsExplicitNotSilent(@TempDir Path home) {
        var k = new FakeKlines();
        k.latest = LocalDate.of(2026, 11, 18);

        var r = registry(ability(k, new FakeFundamentals(), new AlertService(new FileAlertStore(home))))
            .invoke("get_price_history", Map.of("code", "600519"));

        assertEquals(ToolStatus.OK, r.status(), r.text());
        assertTrue(r.text().contains("没有 K 线"), r.text());
        assertTrue(r.text().contains("停牌"), "要解释可能原因: " + r.text());
        assertTrue(r.text().contains("2026-11-18"), "要给出已有数据最新日期: " + r.text());
    }

    @Test
    void priceHistoryTruncatesAndNotes(@TempDir Path home) {
        var k = new FakeKlines();
        var bars = new ArrayList<KLineBar>();
        for (int i = 16; i <= 20; i++) bars.add(bar(LocalDate.of(2026, 11, i), String.valueOf(100 + i)));
        k.bars = bars;

        var reg = registry(ability(k, new FakeFundamentals(), new AlertService(new FileAlertStore(home))));
        var r = reg.invoke("get_price_history", Map.of("code", "600519", "limit", 2));

        assertEquals(ToolStatus.OK, r.status(), r.text());
        assertTrue(r.text().contains("仅显示最近 2 根"), r.text());
        assertTrue(r.text().contains("2026-11-20"), r.text());
        assertFalse(r.text().contains("\n2026-11-16"),
            "被截掉的最早几根不应出现在明细表: " + r.text());

        var clamped = reg.invoke("get_price_history", Map.of("code", "600519", "limit", 600));
        assertEquals(ToolStatus.OK, clamped.status(), clamped.text());
        assertTrue(clamped.text().contains("超过 500"), clamped.text());
    }

    @Test
    void priceHistoryRejectsBadInputBeforeTouchingData(@TempDir Path home) {
        var k = new FakeKlines();
        var reg = registry(ability(k, new FakeFundamentals(), new AlertService(new FileAlertStore(home))));

        var badCode = reg.invoke("get_price_history", Map.of("code", "12345"));
        assertEquals(ToolStatus.FAILED, badCode.status());
        assertTrue(badCode.text().contains("代码格式"), badCode.text());

        var badDate = reg.invoke("get_price_history",
            Map.of("code", "600519", "from", "2024/01/01"));
        assertEquals(ToolStatus.FAILED, badDate.status());
        assertTrue(badDate.text().contains("YYYY-MM-DD"), badDate.text());

        var reversed = reg.invoke("get_price_history",
            Map.of("code", "600519", "from", "2024-06-01", "to", "2024-01-01"));
        assertEquals(ToolStatus.FAILED, reversed.status());
        assertTrue(reversed.text().contains("from 不能晚于 to"), reversed.text());

        var badAdjust = reg.invoke("get_price_history",
            Map.of("code", "600519", "adjust", "hfq"));
        assertEquals(ToolStatus.FAILED, badAdjust.status());
        assertTrue(badAdjust.text().contains("adjust"), badAdjust.text());

        assertEquals(0, k.qfqCalls + k.rawCalls, "参数错误不得查询数据层");
    }

    // ── get_fundamentals ────────────────────────────────────

    @Test
    void fundamentalsRendersMultiplePeriods(@TempDir Path home) {
        var f = new FakeFundamentals();
        f.rows = List.of(
            "{\"reportDate\":\"2026-09-30\",\"announceDate\":\"2026-10-28\",\"revenue\":123.4,"
                + "\"netProfit\":56.7,\"roe\":12.3,\"eps\":1.2,\"bps\":10.1,\"grossMargin\":40.5,"
                + "\"netMargin\":20.1,\"debtRatio\":30.2,\"currentRatio\":1.8,\"revenueYoy\":9.9,"
                + "\"netProfitYoy\":8.8,\"opCashFlowPerShare\":2.2,\"totalAssets\":1000,"
                + "\"totalEquity\":800}",
            "{\"reportDate\":\"2026-06-30\",\"revenue\":100,\"netProfit\":40}");

        var r = registry(ability(new FakeKlines(), f, new AlertService(new FileAlertStore(home))))
            .invoke("get_fundamentals", Map.of("code", "600519", "quarters", 4));

        assertEquals(ToolStatus.OK, r.status(), r.text());
        assertTrue(r.text().contains("2026-09-30"), r.text());
        assertTrue(r.text().contains("Q3（推断）"), r.text());
        assertTrue(r.text().contains("H1（推断）"), r.text());
        assertTrue(r.text().contains("披露：2026-10-28"), r.text());
        assertTrue(r.text().contains("123.4"), r.text());
        assertTrue(r.text().contains("ROE：12.3%"), r.text());
        assertTrue(r.text().contains("营收同比：9.9%"), r.text());
        assertTrue(r.text().contains("\"revenueYoy\":\"9.90%\""), r.text());
        assertTrue(r.text().contains("0 可能表示未披露"), "必须说明 0 不等于真实为 0: " + r.text());
        assertEquals(4, f.lastMaxQuarters);
        assertEquals(90, f.lastLag, "披露滞后口径由工具固定为 90 天");
    }

    @Test
    void fundamentalsDerivesSingleQuarterFromCumulativeRows(@TempDir Path home) {
        var f = new FakeFundamentals();
        f.rows = List.of(
            "{\"reportDate\":\"2026-09-30\",\"revenue\":12000000000,\"netProfit\":3000000000,"
                + "\"grossMargin\":40,\"netMargin\":25}",
            "{\"reportDate\":\"2026-06-30\",\"revenue\":8000000000,\"netProfit\":2000000000,"
                + "\"grossMargin\":30,\"netMargin\":25}");

        var r = registry(ability(new FakeKlines(), f, new AlertService(new FileAlertStore(home))))
            .invoke("get_fundamentals", Map.of("code", "600519", "quarters", 4));

        assertEquals(ToolStatus.OK, r.status(), r.text());
        assertTrue(r.text().contains("单季反推（2026Q3"), r.text());
        assertTrue(r.text().contains("营收 40.00 亿元"), r.text());
        assertTrue(r.text().contains("净利 10.00 亿元"), r.text());
        assertTrue(r.text().contains("毛利率 60.00%"), r.text());
        assertTrue(r.text().contains("净利率 25.00%"), r.text());
    }

    @Test
    void fundamentalsEmptyAndClampAreExplicit(@TempDir Path home) {
        var f = new FakeFundamentals();
        var reg = registry(ability(new FakeKlines(), f, new AlertService(new FileAlertStore(home))));

        var empty = reg.invoke("get_fundamentals", Map.of("code", "600519"));
        assertEquals(ToolStatus.OK, empty.status(), empty.text());
        assertTrue(empty.text().contains("没有可用财报"), empty.text());

        f.rows = List.of("{\"reportDate\":\"2026-06-30\"}");
        var clamped = reg.invoke("get_fundamentals", Map.of("code", "600519", "quarters", 99));
        assertEquals(ToolStatus.OK, clamped.status(), clamped.text());
        assertEquals(16, f.lastMaxQuarters);
        assertTrue(clamped.text().contains("超过 16"), clamped.text());
    }

    // ── 预警 ────────────────────────────────────────────────

    @Test
    void alertsCreateListDuplicateAndCancel(@TempDir Path home) {
        var alerts = new AlertService(new FileAlertStore(home));
        var reg = registry(ability(new FakeKlines(), new FakeFundamentals(), alerts));

        var empty = reg.invoke("list_alerts", Map.of());
        assertEquals(ToolStatus.OK, empty.status(), empty.text());
        assertTrue(empty.text().contains("没有价格预警"), empty.text());

        var created = reg.invoke("create_price_alert", Map.of(
            "code", "600519", "target_price", 1500, "direction", "above", "name", "贵州茅台"));
        assertEquals(ToolStatus.OK, created.status(), created.text());
        assertTrue(created.text().contains("已创建预警"), created.text());
        assertEquals(1, alerts.list(AccountContext.LOCAL_ID).size());

        var duplicate = reg.invoke("create_price_alert", Map.of(
            "code", "600519", "target_price", 1500, "direction", "above"));
        assertEquals(ToolStatus.OK, duplicate.status(), duplicate.text());
        assertTrue(duplicate.text().contains("已存在相同预警"), duplicate.text());
        assertEquals(1, alerts.list(AccountContext.LOCAL_ID).size(), "重复预警不得重复写入");

        var listed = reg.invoke("list_alerts", Map.of());
        assertTrue(listed.text().contains("600519"), listed.text());
        assertTrue(listed.text().contains("贵州茅台"), listed.text());
        assertTrue(listed.text().contains("高于"), listed.text());
        assertTrue(listed.text().contains("监控中"), listed.text());

        var cancelled = reg.invoke("cancel_price_alert", Map.of("code", "600519"));
        assertEquals(ToolStatus.OK, cancelled.status(), cancelled.text());
        assertTrue(cancelled.text().contains("1 条价格预警"), cancelled.text());
        assertTrue(alerts.list(AccountContext.LOCAL_ID).isEmpty());

        var again = reg.invoke("cancel_price_alert", Map.of("code", "600519"));
        assertEquals(ToolStatus.FAILED, again.status(), "没有预警不能静默成功");
        assertTrue(again.text().contains("没有 600519 的价格预警"), again.text());
    }

    @Test
    void alertsRejectBadTargetAndDirection(@TempDir Path home) {
        var reg = registry(ability(new FakeKlines(), new FakeFundamentals(), new AlertService(new FileAlertStore(home))));

        var zero = reg.invoke("create_price_alert",
            Map.of("code", "600519", "target_price", 0, "direction", "above"));
        assertEquals(ToolStatus.FAILED, zero.status());
        assertTrue(zero.text().contains("target_price"), zero.text());

        var badDirection = reg.invoke("create_price_alert",
            Map.of("code", "600519", "target_price", 10, "direction", "up"));
        assertEquals(ToolStatus.FAILED, badDirection.status());
        assertTrue(badDirection.text().contains("direction"), badDirection.text());

        var badCode = reg.invoke("create_price_alert",
            Map.of("code", "12345", "target_price", 10, "direction", "above"));
        assertEquals(ToolStatus.FAILED, badCode.status());
        assertTrue(badCode.text().contains("代码格式"), badCode.text());
    }

    @Test
    void alertsAreAccountScoped(@TempDir Path home) {
        var alerts = new AlertService(new FileAlertStore(home));
        var ability = ability(new FakeKlines(), new FakeFundamentals(), alerts);
        var family = new AccountContext("family", "家人账户", null, Market.CN);

        registry(ability).invoke("create_price_alert",
            Map.of("code", "600519", "target_price", 1500, "direction", "above"));

        var familyList = new ToolRegistry()
            .registerAll(ability.toolsFor(new AbilityContext("family", "家人账户", "CN",
                AbilityContext.EventSink.NOOP)))
            .invoke("list_alerts", Map.of());
        assertTrue(familyList.text().contains("没有价格预警"),
            "另一账户不得看到 local 的预警: " + familyList.text());

        var familyCancel = new ToolRegistry()
            .registerAll(ability.toolsFor(new AbilityContext("family", "家人账户", "CN",
                AbilityContext.EventSink.NOOP)))
            .invoke("cancel_price_alert", Map.of("code", "600519"));
        assertEquals(ToolStatus.FAILED, familyCancel.status(),
            "另一账户不能取消别人的预警");
    }

    /** 无账户时服务层直接拒绝 —— 预警是"我的关注"，不是机器级配置。 */
    @Test
    void alertsRequireAnAccount(@TempDir Path home) {
        var alerts = new AlertService(new FileAlertStore(home));
        var e = assertThrows(IllegalArgumentException.class,
            () -> alerts.add("", "600519", "贵州茅台", new BigDecimal("100"), "above"));
        assertTrue(e.getMessage().contains("必须指定账户"), e.getMessage());
    }

    // ── get_market_overview ─────────────────────────────────

    private static MarketAbility overviewAbility(FakeKlines k, Path home) {
        return new MarketAbility(null, null, null, null, k, new FakeFundamentals(),
            new AlertService(new FileAlertStore(home)));
    }

    @Test
    void marketOverviewRendersThreeIndexes(@TempDir Path home) {
        var k = new FakeKlines();
        for (String code : List.of("000001", "399001", "399006")) {
            k.indexBars.put(code, List.of(
                indexBar(LocalDate.of(2026, 11, 18), "3000", "5000"),
                indexBar(LocalDate.of(2026, 11, 19), "3030", "5100"),
                indexBar(LocalDate.of(2026, 11, 20), "3060", "5200")));
            k.latestByCode.put(code, LocalDate.of(2026, 11, 20));
        }

        var r = registry(overviewAbility(k, home)).invoke("get_market_overview", Map.of());

        assertEquals(ToolStatus.OK, r.status(), r.text());
        assertTrue(r.text().contains("上证指数"), r.text());
        assertTrue(r.text().contains("深证成指"), r.text());
        assertTrue(r.text().contains("创业板指"), r.text());
        assertTrue(r.text().contains("截至 2026-11-20"), r.text());
        assertTrue(r.text().contains("收盘 3060"), r.text());
        assertTrue(r.text().contains("涨跌 +0.99%"), r.text());
        assertFalse(r.text().contains("成交额 0.52 亿"),
            "指数 K 线源没有真实成交额，不能把 bar.amount 当成交额展示: " + r.text());
        assertTrue(r.text().contains("不展示成交额"), r.text());
        assertTrue(r.text().indexOf("2026-11-20") < r.text().indexOf("2026-11-18"),
            "最近一天应排在最前: " + r.text());
        assertFalse(r.text().contains("缺失："), r.text());
    }

    @Test
    void marketOverviewMarksMissingIndexes(@TempDir Path home) {
        var k = new FakeKlines();
        k.indexBars.put("399001", List.of(indexBar(LocalDate.of(2026, 11, 20), "14000", "8000")));
        k.latestByCode.put("399001", LocalDate.of(2026, 11, 20));

        var r = registry(overviewAbility(k, home)).invoke("get_market_overview", Map.of());

        assertEquals(ToolStatus.OK, r.status(), r.text());
        assertTrue(r.text().contains("深证成指"), r.text());
        assertTrue(r.text().contains("缺失：上证指数（000001）"), r.text());
        assertTrue(r.text().contains("缺失：") && r.text().contains("创业板指（399006）"), r.text());
        assertTrue(r.text().contains("未用 0 代替"), r.text());
    }

    @Test
    void marketOverviewFallsBackToCurrentIndexSnapshot(@TempDir Path home) {
        var k = new FakeKlines();   // 没有本地指数 K 线
        var quotes = new LatestQuotePort() {
            @Override public GlobalQuote latest(StockIdentity stock) { return null; }
            @Override public Map<String, GlobalQuote> latestBatch(List<String> codes, Market market) {
                return Map.of();
            }
            @Override public Map<String, GlobalQuote> latestBySymbols(List<String> symbols) {
                return Map.of(
                    "000001", GlobalQuote.builder(StockIdentity.of("000001", Market.CN))
                        .name("上证指数").curPrice(new BigDecimal("3600.62")).build(),
                    "399001", GlobalQuote.builder(StockIdentity.of("399001", Market.CN))
                        .name("深证成指").curPrice(new BigDecimal("10599.24")).build(),
                    "399006", GlobalQuote.builder(StockIdentity.of("399006", Market.CN))
                        .name("创业板指").curPrice(new BigDecimal("2301.07")).build());
            }
        };
        var ability = new MarketAbility(quotes, null, null, null, k,
            new FakeFundamentals(), new AlertService(new FileAlertStore(home)));
        var r = registry(ability).invoke("get_market_overview", Map.of());

        assertEquals(ToolStatus.OK, r.status(), r.text());
        assertTrue(r.text().contains("当前快照"), r.text());
        assertTrue(r.text().contains("上证指数"), r.text());
        assertTrue(r.text().contains("3600.62"), r.text());
        assertTrue(r.text().contains("不是历史走势"), r.text());
    }

    @Test
    void quoteAliasRoutesIndexThroughSymbolSnapshot(@TempDir Path home) {
        var quote = GlobalQuote.builder(StockIdentity.of("000001", Market.CN))
            .name("上证指数").curPrice(new BigDecimal("3600.62")).build();
        var quotes = new LatestQuotePort() {
            @Override public GlobalQuote latest(StockIdentity stock) {
                return GlobalQuote.builder(stock).name("平安银行")
                    .curPrice(new BigDecimal("12.13")).build();
            }
            @Override public Map<String, GlobalQuote> latestBatch(List<String> codes, Market market) {
                return Map.of();
            }
            @Override public Map<String, GlobalQuote> latestBySymbols(List<String> symbols) {
                return Map.of("000001", quote);
            }
        };
        var ability = new MarketAbility(quotes, null, null, null, new FakeKlines(),
            new FakeFundamentals(), new AlertService(new FileAlertStore(home)));

        var r = registry(ability).invoke("get_quotes", Map.of("code", "SH000001"));
        assertEquals(ToolStatus.OK, r.status(), r.text());
        assertTrue(r.text().contains("上证指数"), r.text());
        assertFalse(r.text().contains("平安银行"), r.text());

        var batch = registry(ability).invoke("get_quotes",
            Map.of("codes", List.of("sh000001", "399001")));
        assertEquals(ToolStatus.OK, batch.status(), batch.text());
        assertTrue(batch.text().contains("上证指数"), batch.text());
    }

    @Test
    void priceHistoryAliasUsesIndexNamespace(@TempDir Path home) {
        var k = new FakeKlines();
        k.indexBars.put("000001", List.of(indexBar(LocalDate.of(2026, 11, 20), "3600.62", "5000")));
        var ability = new MarketAbility(null, null, null, null, k,
            new FakeFundamentals(), new AlertService(new FileAlertStore(home)));

        var r = registry(ability).invoke("get_price_history",
            Map.of("code", "000001.SH", "from", "2026-11-01", "to", "2026-11-20"));
        assertEquals(ToolStatus.OK, r.status(), r.text());
        assertTrue(r.text().contains("上证指数"), r.text());
        assertTrue(r.text().contains("3600.62"), r.text());
    }

    @Test
    void marketOverviewDateBeforeDataFailsExplicitly(@TempDir Path home) {
        var k = new FakeKlines();
        k.indexBars.put("000001", List.of(indexBar(LocalDate.of(2026, 11, 20), "3000", "5000")));

        var r = registry(overviewAbility(k, home)).invoke("get_market_overview",
            Map.of("date", "1990-01-01"));

        assertEquals(ToolStatus.FAILED, r.status(), r.text());
        assertTrue(r.text().contains("没有指数 K 线"), r.text());
    }

    @Test
    void marketOverviewClampsLimitAndFutureDate(@TempDir Path home) {
        var k = new FakeKlines();
        k.indexBars.put("000001", List.of(
            indexBar(LocalDate.of(2026, 11, 19), "3000", "5000"),
            indexBar(LocalDate.of(2026, 11, 20), "3030", "5100")));
        k.latestByCode.put("000001", LocalDate.of(2026, 11, 20));

        var r = registry(overviewAbility(k, home)).invoke("get_market_overview",
            Map.of("limit", 99, "date", "2099-01-01"));

        assertEquals(ToolStatus.OK, r.status(), r.text());
        assertTrue(r.text().contains("超过 20"), r.text());
        assertTrue(r.text().contains("晚于今天"), r.text());
    }
}
