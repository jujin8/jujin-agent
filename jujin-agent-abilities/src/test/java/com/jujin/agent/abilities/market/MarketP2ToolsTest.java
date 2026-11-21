package com.jujin.agent.abilities.market;

import com.jujin.agent.account.WatchlistStore;
import com.jujin.agent.market.client.GlobalQuote;
import com.jujin.agent.runtime.core.ToolStatus;
import com.jujin.agent.runtime.tool.Tool;
import com.jujin.agent.runtime.tool.ToolRegistry;
import com.jujin.agent.storage.AccountContext;
import com.jujin.agent.storage.Market;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.math.BigDecimal;
import java.nio.file.Path;
import java.time.Instant;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * P2：批量自选报价 + 交易日历（全部离线；批量取数用注入的 fake）。
 *
 * <p>钉住的边界：
 * <ul>
 *   <li>codes 只查行情、**不改自选**；只有默认 scope 才读账户自选（账户隔离）；</li>
 *   <li>缺失报价逐只列出、不用 0；整批失败/限流明确 FAILED；</li>
 *   <li>超过 50 截断；无效代码在取数前拦；</li>
 *   <li>交易日历：交易日/周末/节假日、上一/下一交易日、表覆盖提示；不判断盘中开闭市。</li>
 * </ul>
 */
class MarketP2ToolsTest {

    static final class FakeBatch implements MarketAbility.BatchQuotes {
        Map<String, GlobalQuote> result = Map.of();
        Exception error;
        int calls;
        List<String> lastCodes;
        Market lastMarket;

        @Override public Map<String, GlobalQuote> fetch(List<String> codes, Market market) throws Exception {
            calls++;
            lastCodes = List.copyOf(codes);
            lastMarket = market;
            if (error != null) throw error;
            return result;
        }
    }

    private static GlobalQuote quote(String code, String name, String price, String prev,
                                     String amount, String pe, String pb) {
        BigDecimal p = new BigDecimal(price);
        return new GlobalQuote(code, name, Market.CN, p, new BigDecimal(prev), p, p, p,
            1_000L, new BigDecimal(amount), new BigDecimal(pe), null, new BigDecimal(pb),
            null, null, null, null, null, null, null, 0d,
            null, null, null, Instant.EPOCH, "test");
    }

    private static Tool quotesTool(Path home, FakeBatch batch, String accountId) {
        var ability = new MarketAbility(null, null, null, new WatchlistStore(home));
        var account = new AccountContext(accountId, accountId, null, Market.CN);
        return ability.watchlistQuotes(account, Market.CN, batch);
    }

    private static Tool statusTool(Path home) {
        return new MarketAbility(null, null, null, new WatchlistStore(home)).marketStatus(Market.CN);
    }

    private static void saveWatchlist(Path home, String account, List<String> codes) {
        new WatchlistStore(home).save(account, Market.CN, new LinkedHashSet<>(codes));
    }

    // ── get_watchlist_quotes ───────────────────────────────

    @Test
    void emptyWatchlistIsExplicitAndDoesNotFetch(@TempDir Path home) throws Exception {
        saveWatchlist(home, "local", List.of());
        var batch = new FakeBatch();
        var r = quotesTool(home, batch, "local").invoke(Map.of());

        assertEquals(ToolStatus.OK, r.status(), r.text());
        assertTrue(r.text().contains("自选为空"), r.text());
        assertEquals(0, batch.calls, "空自选不得发起行情请求");
    }

    @Test
    void explicitCodesQueryQuotesWithoutTouchingWatchlist(@TempDir Path home) throws Exception {
        saveWatchlist(home, "local", List.of("600519"));
        var batch = new FakeBatch();
        batch.result = Map.of("000001", quote("000001", "平安银行", "11.00", "10.00", "12345", "8.5", "0.9"));

        var r = quotesTool(home, batch, "local").invoke(Map.of("codes", List.of("000001")));

        assertEquals(ToolStatus.OK, r.status(), r.text());
        assertEquals(List.of("000001"), batch.lastCodes, "codes 只查这些代码");
        assertTrue(r.text().contains("平安银行"), r.text());
        assertTrue(r.text().contains("涨跌 +10.00%"), r.text());
        assertEquals(Set.of("600519"),
            new WatchlistStore(home).load("local", Market.CN), "codes 不得改动自选");
    }

    @Test
    void watchlistScopeUsesCurrentAccountOnly(@TempDir Path home) throws Exception {
        saveWatchlist(home, "local", List.of("600519"));
        var batch = new FakeBatch();
        batch.result = Map.of("600519", quote("600519", "贵州茅台", "1500", "1400", "99999", "30", "9"));

        var r = quotesTool(home, batch, "local").invoke(Map.of("scope", "watchlist"));
        assertEquals(ToolStatus.OK, r.status(), r.text());
        assertEquals(List.of("600519"), batch.lastCodes);
        assertTrue(r.text().contains("来自当前账户自选"), r.text());

        saveWatchlist(home, "family", List.of());
        var family = quotesTool(home, batch, "family").invoke(Map.of());
        assertEquals(ToolStatus.OK, family.status(), family.text());
        assertTrue(family.text().contains("自选为空"), "另一账户不得看到 local 的自选: " + family.text());
    }

    @Test
    void missingQuotesAreListedNotZeroed(@TempDir Path home) throws Exception {
        saveWatchlist(home, "local", List.of("600519", "000002"));
        var batch = new FakeBatch();
        batch.result = Map.of("600519", quote("600519", "贵州茅台", "1500", "1400", "99999", "30", "9"));

        var r = quotesTool(home, batch, "local").invoke(Map.of());

        assertEquals(ToolStatus.OK, r.status(), r.text());
        assertTrue(r.text().contains("请求 2 只，取到 1 只"), r.text());
        assertTrue(r.text().contains("缺少报价：000002"), r.text());
        assertTrue(r.text().contains("未用 0 代替"), r.text());
        assertFalse(r.text().contains("000002 0"), "缺失不能用 0 冒充: " + r.text());
    }

    @Test
    void moreThan50CodesAreTruncated(@TempDir Path home) throws Exception {
        var codes = new java.util.ArrayList<String>();
        for (int i = 0; i < 51; i++) codes.add(String.format("6%05d", i));
        var batch = new FakeBatch();
        batch.result = Map.of(codes.get(0), quote(codes.get(0), "示例", "10", "9", "100", "1", "1"));

        var r = quotesTool(home, batch, "local").invoke(Map.of("codes", codes));

        assertEquals(ToolStatus.OK, r.status(), r.text());
        assertEquals(50, batch.lastCodes.size(), "最多查 50 个");
        assertTrue(r.text().contains("超过 50"), r.text());
    }

    @Test
    void allMissingOrFetchErrorFails(@TempDir Path home) throws Exception {
        var batch = new FakeBatch();
        batch.result = Map.of();
        var empty = quotesTool(home, batch, "local").invoke(Map.of("codes", List.of("600519")));
        assertEquals(ToolStatus.FAILED, empty.status(), empty.text());
        assertTrue(empty.text().contains("未取到任何报价"), empty.text());

        batch.error = new java.io.IOException("rate limited");
        var failed = quotesTool(home, batch, "local").invoke(Map.of("codes", List.of("600519")));
        assertEquals(ToolStatus.FAILED, failed.status(), failed.text());
        assertTrue(failed.text().contains("限流/网络"), failed.text());
    }

    @Test
    void invalidCodesAreRejectedBeforeFetch(@TempDir Path home) throws Exception {
        var batch = new FakeBatch();
        var r = quotesTool(home, batch, "local").invoke(Map.of("codes", List.of("12345")));

        assertEquals(ToolStatus.FAILED, r.status(), r.text());
        assertTrue(r.text().contains("无效代码"), r.text());
        assertEquals(0, batch.calls, "无效代码不得发起行情请求");
    }

    // ── get_market_status ──────────────────────────────────

    @Test
    void tradingDayReportsPrevAndNext(@TempDir Path home) throws Exception {
        var r = statusTool(home).invoke(Map.of("date", "2026-11-20"));

        assertEquals(ToolStatus.OK, r.status(), r.text());
        assertTrue(r.text().contains("2026-11-20（周五）"), r.text());
        assertTrue(r.text().contains("是否交易日：是"), r.text());
        assertTrue(r.text().contains("上一交易日：2026-11-19"), r.text());
        assertTrue(r.text().contains("下一交易日：2026-11-23"), r.text());
        assertTrue(r.text().contains("不判断盘中开闭市"), r.text());
    }

    @Test
    void weekendAndHolidayAreNotTradingDays(@TempDir Path home) throws Exception {
        var weekend = statusTool(home).invoke(Map.of("date", "2026-11-21"));
        assertEquals(ToolStatus.OK, weekend.status(), weekend.text());
        assertTrue(weekend.text().contains("是否交易日：否"), weekend.text());
        assertTrue(weekend.text().contains("上一交易日：2026-11-20"), weekend.text());
        assertTrue(weekend.text().contains("下一交易日：2026-11-23"), weekend.text());

        var holiday = statusTool(home).invoke(Map.of("date", "2026-10-01"));
        assertEquals(ToolStatus.OK, holiday.status(), holiday.text());
        assertTrue(holiday.text().contains("是否交易日：否"), holiday.text());
        assertTrue(holiday.text().contains("上一交易日：2026-09-30"), holiday.text());
        assertTrue(holiday.text().contains("下一交易日：2026-10-08"), holiday.text());
    }

    @Test
    void marketOverrideAndCoverageWarning(@TempDir Path home) throws Exception {
        var us = statusTool(home).invoke(Map.of("date", "2026-11-20", "market", "US"));
        assertEquals(ToolStatus.OK, us.status(), us.text());
        assertTrue(us.text().contains("市场状态 · US"), us.text());
        assertTrue(us.text().contains("本次按 US 判断"), us.text());

        var far = statusTool(home).invoke(Map.of("date", "2031-01-02"));
        assertTrue(far.text().contains("2029"), "超出 CN 假日表要提示: " + far.text());
    }

    @Test
    void badMarketOrDateFailsExplicitly(@TempDir Path home) throws Exception {
        var badMarket = statusTool(home).invoke(Map.of("market", "JP"));
        assertEquals(ToolStatus.FAILED, badMarket.status(), badMarket.text());
        assertTrue(badMarket.text().contains("CN/US/HK"), badMarket.text());

        var badDate = statusTool(home).invoke(Map.of("date", "2026/11/20"));
        assertEquals(ToolStatus.FAILED, badDate.status(), badDate.text());
        assertTrue(badDate.text().contains("YYYY-MM-DD"), badDate.text());
    }

    /** 与新工具注册表的声明保持一致（P2 三工具都是 READ，不进审批）。 */
    @Test
    void newToolsAreReadOnly(@TempDir Path home) {
        var ability = new MarketAbility(null, null, null, null);
        var reg = new ToolRegistry().registerAll(ability.toolsFor(
            com.jujin.agent.runtime.tool.AbilityContext.local("CN")));
        assertTrue(reg.has("get_watchlist_quotes"));
        assertTrue(reg.has("get_market_status"));
        assertFalse(reg.sideEffectingNames().contains("get_watchlist_quotes"));
        assertFalse(reg.sideEffectingNames().contains("get_market_status"));
    }

}
