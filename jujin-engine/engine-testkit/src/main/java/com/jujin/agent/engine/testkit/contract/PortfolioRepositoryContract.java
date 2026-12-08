package com.jujin.agent.engine.testkit.contract;

import com.jujin.agent.quant.portfolio.Holding;
import com.jujin.agent.quant.portfolio.PortfolioCodec;
import com.jujin.agent.quant.portfolio.PortfolioRepository;
import com.jujin.agent.quant.portfolio.PortfolioSnapshot;
import com.jujin.agent.quant.portfolio.Trade;
import com.jujin.agent.quant.portfolio.TradeDecision;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@link PortfolioRepository} 的端口契约 —— 文件与 Postgres 共用。
 *
 * <p>组合是“现金/交易/持仓必须一起更新”的整快照；字段映射已经抽到 `PortfolioCodec`，
 * 这里从端口层钉住“换存储后同一份组合还能原样读回”。版本 CAS 是 cloud 专属语义，
 * 由 `PostgresIntegrationTest` 单独覆盖。
 */
public abstract class PortfolioRepositoryContract {

    protected abstract PortfolioRepository repository();

    private static PortfolioSnapshot snapshot() {
        return new PortfolioSnapshot(new BigDecimal("123.45"),
            List.of(new Trade("2026-11-18", "600519", "贵州茅台",
                TradeDecision.BUY, 20, new BigDecimal("1680"), 100, new BigDecimal("5.2"), "契约测试")),
            List.of(new Holding("600519", "贵州茅台", 100,
                new BigDecimal("1680"))));
    }

    @Test
    void emptySnapshotUsesInitialCash() {
        var loaded = repository().load("contract-portfolio-empty-" + System.nanoTime());
        assertEquals(0, PortfolioCodec.INITIAL_CASH.compareTo(loaded.cash()));
        assertTrue(loaded.trades().isEmpty());
        assertTrue(loaded.holdings().isEmpty());
    }

    @Test
    void saveAndLoadRoundTripsCashTradesAndHoldings() {
        String account = "contract-portfolio-" + System.nanoTime();
        repository().save(account, snapshot());

        var loaded = repository().load(account);
        assertEquals(0, new BigDecimal("123.45").compareTo(loaded.cash()));
        assertEquals(1, loaded.trades().size());
        var trade = loaded.trades().get(0);
        assertEquals("600519", trade.code());
        assertEquals(TradeDecision.BUY, trade.decision());
        assertEquals(100, trade.shares());
        assertEquals(0, new BigDecimal("5.2").compareTo(trade.fee()));
        assertEquals(1, loaded.holdings().size());
        var holding = loaded.holdings().get(0);
        assertEquals(100, holding.shares());
        assertEquals(0, new BigDecimal("1680").compareTo(holding.costBasis()));
    }

    @Test
    void accountsAreIsolated() {
        String a = "contract-portfolio-a-" + System.nanoTime();
        String b = "contract-portfolio-b-" + System.nanoTime();
        repository().save(a, snapshot());

        var other = repository().load(b);
        assertEquals(0, PortfolioCodec.INITIAL_CASH.compareTo(other.cash()));
        assertTrue(other.trades().isEmpty(), "B 不能读到 A 的交易");
        assertTrue(other.holdings().isEmpty(), "B 不能读到 A 的持仓");
    }
}
