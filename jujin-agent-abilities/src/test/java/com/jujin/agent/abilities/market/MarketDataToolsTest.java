package com.jujin.agent.abilities.market;

import com.jujin.agent.account.AlertService;
import com.jujin.agent.runtime.core.ToolStatus;
import com.jujin.agent.runtime.tool.AbilityContext;
import com.jujin.agent.runtime.tool.ToolRegistry;
import com.jujin.agent.storage.AccountContext;
import com.jujin.agent.storage.KLineBar;
import com.jujin.agent.storage.Market;
import com.jujin.agent.storage.db.KlineStore;
import com.jujin.agent.storage.model.KlinePeriod;
import com.jujin.agent.storage.port.FundamentalPort;
import com.jujin.agent.storage.port.KlineReadPort;
import com.jujin.agent.storage.port.SectorPort;
import com.jujin.agent.storage.model.SectorDay;
import com.jujin.agent.storage.model.SectorEntry;
import com.jujin.agent.quant.factor.SectorHeatService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.math.BigDecimal;
import java.nio.file.Path;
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

    /** 板块快照端口 fake：distinctSources + query 即 SectorHeatService 的全部输入。 */
    static final class FakeSectorPort implements SectorPort {
        List<String[]> sources = List.of();
        List<SectorDay> days = List.of();

        @Override public Optional<LocalDate> latestDate(String source, String type) {
            return days.isEmpty() ? Optional.empty() : Optional.of(days.get(0).date());
        }

        @Override public List<SectorDay> query(String source, String type, LocalDate from, LocalDate to) {
            return days;
        }

        @Override public List<String[]> distinctSources() {
            return sources;
        }

        @Override public String signature() {
            return days.size() + "@" + (days.isEmpty() ? "" : days.get(0).date());
        }
    }

    private static KLineBar indexBar(LocalDate date, String close, String amountWan) {
        return new KlineStore.Bar(date, new BigDecimal(close), new BigDecimal(close),
            new BigDecimal(close), new BigDecimal(close), 1000L, new BigDecimal(amountWan));
    }

    // ── get_price_history ───────────────────────────────────

    @Test
    void priceHistoryDefaultsToQfqAndRendersBars(@TempDir Path home) {
        var k = new FakeKlines();
        k.bars = List.of(bar(LocalDate.of(2026, 11, 19), "100.5"),
            bar(LocalDate.of(2026, 11, 20), "101.25"));
        k.latest = LocalDate.of(2026, 11, 20);

        var r = registry(ability(k, new FakeFundamentals(), new AlertService(home)))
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

        var r = registry(ability(k, new FakeFundamentals(), new AlertService(home)))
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

        var r = registry(ability(k, new FakeFundamentals(), new AlertService(home)))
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

        var reg = registry(ability(k, new FakeFundamentals(), new AlertService(home)));
        var r = reg.invoke("get_price_history", Map.of("code", "600519", "limit", 2));

        assertEquals(ToolStatus.OK, r.status(), r.text());
        assertTrue(r.text().contains("仅显示最近 2 根"), r.text());
        assertTrue(r.text().contains("2026-11-20"), r.text());
        assertFalse(r.text().contains("2026-11-16"), "被截掉的最早几根不应出现: " + r.text());

        var clamped = reg.invoke("get_price_history", Map.of("code", "600519", "limit", 600));
        assertEquals(ToolStatus.OK, clamped.status(), clamped.text());
        assertTrue(clamped.text().contains("超过 500"), clamped.text());
    }

    @Test
    void priceHistoryRejectsBadInputBeforeTouchingData(@TempDir Path home) {
        var k = new FakeKlines();
        var reg = registry(ability(k, new FakeFundamentals(), new AlertService(home)));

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

        var r = registry(ability(new FakeKlines(), f, new AlertService(home)))
            .invoke("get_fundamentals", Map.of("code", "600519", "quarters", 4));

        assertEquals(ToolStatus.OK, r.status(), r.text());
        assertTrue(r.text().contains("2026-09-30"), r.text());
        assertTrue(r.text().contains("Q3（推断）"), r.text());
        assertTrue(r.text().contains("H1（推断）"), r.text());
        assertTrue(r.text().contains("披露：2026-10-28"), r.text());
        assertTrue(r.text().contains("123.4"), r.text());
        assertTrue(r.text().contains("ROE：12.3%"), r.text());
        assertTrue(r.text().contains("营收同比：9.9%"), r.text());
        assertTrue(r.text().contains("0 可能表示未披露"), "必须说明 0 不等于真实为 0: " + r.text());
        assertEquals(4, f.lastMaxQuarters);
        assertEquals(90, f.lastLag, "披露滞后口径由工具固定为 90 天");
    }

    @Test
    void fundamentalsEmptyAndClampAreExplicit(@TempDir Path home) {
        var f = new FakeFundamentals();
        var reg = registry(ability(new FakeKlines(), f, new AlertService(home)));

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
        var alerts = new AlertService(home);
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
        var reg = registry(ability(new FakeKlines(), new FakeFundamentals(), new AlertService(home)));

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
        var alerts = new AlertService(home);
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
        var alerts = new AlertService(home);
        var e = assertThrows(IllegalArgumentException.class,
            () -> alerts.add("", "600519", "贵州茅台", new BigDecimal("100"), "above"));
        assertTrue(e.getMessage().contains("必须指定账户"), e.getMessage());
    }

    // ── get_market_overview ─────────────────────────────────

    private static MarketAbility overviewAbility(FakeKlines k, Path home) {
        return new MarketAbility(null, null, null, null, k, new FakeFundamentals(),
            new AlertService(home), null);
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
        assertTrue(r.text().contains("成交额 0.52 亿"), r.text());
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

    // ── get_sector_heat ─────────────────────────────────────

    private static SectorHeatService sectorHeat(Path dir, FakeSectorPort port) {
        return new SectorHeatService(dir, null, null, port);
    }

    @Test
    void sectorHeatEmptyIsExplicit(@TempDir Path home) {
        var ability = new MarketAbility(null, null, null, null,
            new FakeKlines(), new FakeFundamentals(), new AlertService(home),
            sectorHeat(home, new FakeSectorPort()));

        var r = registry(ability).invoke("get_sector_heat", Map.of());

        assertEquals(ToolStatus.OK, r.status(), r.text());
        assertTrue(r.text().contains("没有板块快照"), r.text());
        assertTrue(r.text().contains("不触发采集"), r.text());
    }

    @Test
    void sectorHeatRendersSortedAndTruncates(@TempDir Path home) {
        var port = new FakeSectorPort();
        port.sources = java.util.List.<String[]>of(new String[]{"eastmoney", "concept"});
        port.days = List.of(new SectorDay(LocalDate.of(2026, 11, 20), List.of(
            new SectorEntry("半导体", 3.5, 10, "600519"),
            new SectorEntry("白酒", -1.2, 5, null))));
        var ability = new MarketAbility(null, null, null, null,
            new FakeKlines(), new FakeFundamentals(), new AlertService(home),
            sectorHeat(home, port));

        var r = registry(ability).invoke("get_sector_heat", Map.of("limit", 1));

        assertEquals(ToolStatus.OK, r.status(), r.text());
        assertTrue(r.text().contains("快照 2026-11-20"), r.text());
        assertTrue(r.text().contains("共 2 个板块，显示前 1"), r.text());
        assertTrue(r.text().contains("半导体"), r.text());
        assertTrue(r.text().contains("涨跌 +3.50%"), r.text());
        assertTrue(r.text().contains("分位 1.000"), r.text());
        assertTrue(r.text().contains("领涨 600519"), r.text());
        assertFalse(r.text().contains("白酒"), "limit 截断后不应出现第二名: " + r.text());
    }

    @Test
    void sectorHeatFallsBackToLatestWithNote(@TempDir Path home) {
        var port = new FakeSectorPort();
        port.sources = java.util.List.<String[]>of(new String[]{"eastmoney", "concept"});
        port.days = List.of(new SectorDay(LocalDate.of(2026, 11, 20), List.of(
            new SectorEntry("半导体", 3.5, 10, "600519"))));
        var ability = new MarketAbility(null, null, null, null,
            new FakeKlines(), new FakeFundamentals(), new AlertService(home),
            sectorHeat(home, port));

        var r = registry(ability).invoke("get_sector_heat", Map.of("date", "2026-11-01"));

        assertEquals(ToolStatus.OK, r.status(), r.text());
        assertTrue(r.text().contains("没有历史板块快照"), r.text());
        assertTrue(r.text().contains("最新快照"), r.text());
        assertTrue(r.text().contains("半导体"), r.text());
        assertTrue(r.text().contains("领涨 600519"), r.text());
    }

    @Test
    void sectorHeatMissingServiceFails(@TempDir Path home) {
        var r = registry(ability(new FakeKlines(), new FakeFundamentals(), new AlertService(home)))
            .invoke("get_sector_heat", Map.of());
        assertEquals(ToolStatus.FAILED, r.status(), r.text());
        assertTrue(r.text().contains("未注入"), r.text());
    }
}
