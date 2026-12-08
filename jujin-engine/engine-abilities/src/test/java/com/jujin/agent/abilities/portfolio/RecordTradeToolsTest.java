package com.jujin.agent.abilities.portfolio;

import com.jujin.agent.runtime.core.ToolStatus;
import com.jujin.agent.runtime.tool.AbilityContext;
import com.jujin.agent.runtime.tool.ToolRegistry;
import com.jujin.agent.quant.portfolio.Holding;
import com.jujin.agent.quant.portfolio.PortfolioPort;
import com.jujin.agent.quant.portfolio.InMemoryPortfolioRepository;
import com.jujin.agent.quant.portfolio.PortfolioService;
import com.jujin.agent.quant.portfolio.TradeSide;
import com.jujin.agent.storage.AccountContext;
import com.jujin.agent.storage.Market;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.math.BigDecimal;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * `record_trade` / `list_holdings` 的行为基线（临时组合文件，不接券商、不碰真实数据）。
 *
 * <p>必须钉住的语义：
 * <ul>
 *   <li>买入扣现金+费用，卖出加现金-费用（A 股印花税只在卖出）；</li>
 *   <li><b>禁止卖空/超卖</b>，<b>现金不足不成交</b>，失败不落盘；</li>
 *   <li>缺行情且未给价格 → 明确失败，不猜价格；</li>
 *   <li>工具输出必须写明"虚拟组合，不接券商"。</li>
 * </ul>
 */
class RecordTradeToolsTest {

    private static final String ACC = AccountContext.LOCAL_ID;
    private static final String CODE = "600519";
    private static final String NAME = "贵州茅台";

    // ── 服务层语义 ──────────────────────────────────────────

    @Test
    void buyDeductsCashAndFee(@TempDir Path home) {
        var svc = new PortfolioService(new InMemoryPortfolioRepository());
        var before = svc.state(ACC);

        var trade = svc.recordTrade(ACC, CODE, NAME, TradeSide.BUY, 100,
            new BigDecimal("100.00"), Market.CN, "测试买入");

        assertNotNull(trade);
        assertEquals(CODE, trade.code());
        assertEquals(100, trade.shares());
        assertTrue(trade.fee().signum() > 0, "A 股买入必须有佣金/过户费");

        var after = svc.state(ACC);
        assertEquals(0, before.cash().subtract(new BigDecimal("10000.00")).subtract(trade.fee())
            .compareTo(after.cash()), "现金 = 原现金 - 成交额 - 费用");
        assertEquals(100, after.holdings().stream()
            .filter(h -> h.code().equals(CODE)).mapToInt(Holding::shares).sum());
        assertEquals(1, after.trades().size());
    }

    @Test
    void sellAddsCashMinusFeeAndReducesFifo(@TempDir Path home) {
        var svc = new PortfolioService(new InMemoryPortfolioRepository());
        svc.recordTrade(ACC, CODE, NAME, TradeSide.BUY, 100,
            new BigDecimal("100.00"), Market.CN, null);
        var before = svc.state(ACC);

        var sell = svc.recordTrade(ACC, CODE, NAME, TradeSide.SELL, 40,
            new BigDecimal("110.00"), Market.CN, "部分止盈");

        assertNotNull(sell);
        assertEquals(40, sell.shares());
        assertTrue(sell.fee().signum() > 0, "A 股卖出含印花税");
        var after = svc.state(ACC);
        assertEquals(0, before.cash().add(new BigDecimal("4400.00")).subtract(sell.fee())
            .compareTo(after.cash()), "现金 = 原现金 + 成交额 - 费用");
        assertEquals(60, after.holdings().stream()
            .filter(h -> h.code().equals(CODE)).mapToInt(Holding::shares).sum());
        assertEquals(2, after.trades().size());
    }

    @Test
    void oversellIsRejectedAndNothingPersists(@TempDir Path home) {
        var svc = new PortfolioService(new InMemoryPortfolioRepository());
        var before = svc.state(ACC);

        var e = assertThrows(IllegalArgumentException.class, () -> svc.recordTrade(
            ACC, CODE, NAME, TradeSide.SELL, 100, new BigDecimal("100.00"),
            Market.CN, null));
        assertTrue(e.getMessage().contains("持仓不足"), e.getMessage());
        assertTrue(e.getMessage().contains("卖空") || e.getMessage().contains("超卖"),
            "错误信息要说明禁止卖空/超卖: " + e.getMessage());

        var after = svc.state(ACC);
        assertTrue(after.trades().isEmpty(), "失败不得写入成交");
        assertTrue(after.holdings().isEmpty(), "失败不得留下持仓");
        assertEquals(0, before.cash().compareTo(after.cash()), "失败不得改变现金");
    }

    @Test
    void insufficientCashIsRejectedAndNothingPersists(@TempDir Path home) {
        var svc = new PortfolioService(new InMemoryPortfolioRepository());
        var before = svc.state(ACC);

        var e = assertThrows(IllegalArgumentException.class, () -> svc.recordTrade(
            ACC, CODE, NAME, TradeSide.BUY, 1_000_000, new BigDecimal("100.00"),
            Market.CN, null));
        assertTrue(e.getMessage().contains("现金不足"), e.getMessage());

        var after = svc.state(ACC);
        assertTrue(after.trades().isEmpty());
        assertTrue(after.holdings().isEmpty());
        assertEquals(0, before.cash().compareTo(after.cash()));
    }

    @Test
    void invalidArgumentsAreRejected(@TempDir Path home) {
        var svc = new PortfolioService(new InMemoryPortfolioRepository());

        assertThrows(IllegalArgumentException.class, () -> svc.recordTrade(
            ACC, " ", NAME, TradeSide.BUY, 100, new BigDecimal("100"), Market.CN, null));
        assertThrows(IllegalArgumentException.class, () -> svc.recordTrade(
            ACC, CODE, NAME, null, 100, new BigDecimal("100"), Market.CN, null));
        assertThrows(IllegalArgumentException.class, () -> svc.recordTrade(
            ACC, CODE, NAME, TradeSide.BUY, 0, new BigDecimal("100"), Market.CN, null));
        assertThrows(IllegalArgumentException.class, () -> svc.recordTrade(
            ACC, CODE, NAME, TradeSide.BUY, 100, null, Market.CN, null));
        assertThrows(IllegalArgumentException.class, () -> svc.recordTrade(
            ACC, CODE, NAME, TradeSide.BUY, 100, BigDecimal.ZERO, Market.CN, null));
        assertTrue(svc.state(ACC).trades().isEmpty(), "非法参数不得落盘");
    }

    @Test
    void marketDefaultsToDetected(@TempDir Path home) {
        var svc = new PortfolioService(new InMemoryPortfolioRepository());
        var t = svc.recordTrade(ACC, CODE, NAME, TradeSide.BUY, 10,
            new BigDecimal("100"), null, null);
        assertNotNull(t);
        assertEquals(1, svc.state(ACC).holdings().size());
    }

    // ── 工具层 ──────────────────────────────────────────────

    private static ToolRegistry registry(PortfolioAbility ability) {
        return new ToolRegistry().registerAll(ability.toolsFor(AbilityContext.local("CN")));
    }

    private static PortfolioAbility ability(PortfolioService svc) {
        return new PortfolioAbility(svc, null, null, null, null);
    }

    @Test
    void recordTradeToolRequiresPriceWhenQuotesUnavailable(@TempDir Path home) {
        var reg = registry(ability(new PortfolioService(new InMemoryPortfolioRepository())));

        var r = reg.invoke("record_trade", Map.of(
            "code", CODE, "side", "BUY", "shares", 100));

        assertEquals(ToolStatus.FAILED, r.status(), "缺价格且无行情时必须失败而不是猜价格");
        assertTrue(r.text().contains("行情"), r.text());
    }

    @Test
    void recordTradeToolBuysAndRendersVirtualPortfolio(@TempDir Path home) {
        var svc = new PortfolioService(new InMemoryPortfolioRepository());
        var reg = registry(ability(svc));

        var r = reg.invoke("record_trade", Map.of(
            "code", CODE, "side", "BUY", "shares", 100, "price", 100.0,
            "name", NAME, "reason", "定投"));

        assertEquals(ToolStatus.OK, r.status(), r.text());
        assertTrue(r.text().contains("虚拟组合"), r.text());
        assertTrue(r.text().contains("不接券商"), r.text());
        assertTrue(r.text().contains("持仓：0 → 100 股"), r.text());
        assertTrue(r.text().contains("现金余额"), r.text());
        assertEquals(100, svc.state(ACC).holdings().get(0).shares());
    }

    @Test
    void recordTradeToolDistinguishesOversellAndInsufficientCash(@TempDir Path home) {
        var reg = registry(ability(new PortfolioService(new InMemoryPortfolioRepository())));

        var oversell = reg.invoke("record_trade", Map.of(
            "code", CODE, "side", "SELL", "shares", 100, "price", 100.0));
        assertEquals(ToolStatus.FAILED, oversell.status());
        assertTrue(oversell.text().contains("持仓不足"), oversell.text());
        assertTrue(oversell.text().contains("未落盘"), oversell.text());

        var poor = reg.invoke("record_trade", Map.of(
            "code", CODE, "side", "BUY", "shares", 1_000_000, "price", 100.0));
        assertEquals(ToolStatus.FAILED, poor.status());
        assertTrue(poor.text().contains("现金不足"), poor.text());
    }

    @Test
    void recordTradeToolRejectsBadSideAndShares(@TempDir Path home) {
        var reg = registry(ability(new PortfolioService(new InMemoryPortfolioRepository())));

        var side = reg.invoke("record_trade", Map.of(
            "code", CODE, "side", "SHORT", "shares", 100, "price", 100.0));
        assertEquals(ToolStatus.FAILED, side.status());
        assertTrue(side.text().contains("BUY 或 SELL"), side.text());

        var shares = reg.invoke("record_trade", Map.of(
            "code", CODE, "side", "BUY", "shares", 0, "price", 100.0));
        assertEquals(ToolStatus.FAILED, shares.status());
        assertTrue(shares.text().contains("shares"), shares.text());
    }

    @Test
    void listHoldingsEmptyThenWithEstimatedPrices(@TempDir Path home) {
        var svc = new PortfolioService(new InMemoryPortfolioRepository());
        var reg = registry(ability(svc));

        var empty = reg.invoke("list_holdings", Map.of());
        assertEquals(ToolStatus.OK, empty.status(), empty.text());
        assertTrue(empty.text().contains("当前没有持仓"), empty.text());
        assertTrue(empty.text().contains("现金"), empty.text());

        svc.recordTrade(ACC, CODE, NAME, TradeSide.BUY, 100,
            new BigDecimal("100.00"), Market.CN, null);

        var held = reg.invoke("list_holdings", Map.of());
        assertEquals(ToolStatus.OK, held.status(), held.text());
        assertTrue(held.text().contains(CODE), held.text());
        assertTrue(held.text().contains(NAME), held.text());
        assertTrue(held.text().contains("100 股"), held.text());
        assertTrue(held.text().contains("行情不可用、按成本价估算"),
            "取不到行情必须标明是估算: " + held.text());
        assertTrue(held.text().contains("总资产"), held.text());
    }
}
