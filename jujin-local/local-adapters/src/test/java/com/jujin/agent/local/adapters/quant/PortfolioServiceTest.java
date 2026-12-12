package com.jujin.agent.local.adapters.quant;

import com.jujin.agent.quant.portfolio.Holding;
import com.jujin.agent.quant.portfolio.PortfolioService;
import com.jujin.agent.quant.portfolio.PortfolioSnapshot;
import com.jujin.agent.quant.portfolio.TradeDecision;
import com.jujin.agent.quant.portfolio.TradeIntent;
import com.jujin.agent.quant.portfolio.TradeSide;

import com.jujin.agent.storage.Market;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 虚拟持仓的行为基线 —— 账户下沉（多账户）之前必须先钉住现有语义。
 *
 * <p>本类同时记录三处在实现里发现的缺陷（用失败断言标出，修复时改断言）：
 * <ol>
 *   <li><b>降级即丢失</b>：{@code load()} 解析失败只打 warn 后吞掉，内存回到
 *       {@code INITIAL_CASH} 且 trades/holdings 为空；下一次 {@code save()} 直接覆盖原文件
 *       → 持仓永久丢失（{@code WatchlistStore} 有备份+不覆盖，此处没有）。</li>
 *   <li><b>非原子写</b>：{@code save()} 用 {@code Files.writeString}，而项目自己的
 *       {@code AtomicFile} 文档写明"store/ 不可丢，截断-重写会留半截 JSON"——
 *       半截文件正是触发上一条的原因。</li>
 *   <li><b>持仓估值算错</b>：{@code state()} 用各 lot 成本价的<b>算术平均</b>乘总股数，
 *       而非按股数加权；多笔不同股数的 lot 会让市值偏离。</li>
 * </ol>
 */
class PortfolioServiceTest {

    private static final String CODE = "600519";
    private static final String NAME = "贵州茅台";
    private static final String ACC = com.jujin.agent.storage.AccountContext.LOCAL_ID;

    // ── 交易语义（当前行为，必须被账户改造保持）────────────────

    @Test
    void buy_createsHoldingAndDeductsCashWithFee(@TempDir Path homeDir) {
        var svc = new PortfolioService(new FilePortfolioRepository(homeDir));
        var before = svc.state(ACC);

        var trade = svc.apply(ACC, intent(TradeDecision.BUY, 50, "100.00"), Market.CN);

        assertNotNull(trade, "BUY 必须成交");
        assertEquals(CODE, trade.code());
        // 50% × 1,000,000 = 500,000 元 / 100 元 = 5000 股
        assertEquals(5000, trade.shares());
        assertTrue(trade.fee().signum() > 0, "A 股买入必须有佣金+过户费");

        var after = svc.state(ACC);
        assertEquals(before.cash().subtract(
                new BigDecimal("100.00").multiply(BigDecimal.valueOf(5000)).add(trade.fee())),
            after.cash(), "现金 = 初始 - 成交额 - 费用");
        assertEquals(1, after.holdings().size());
        assertEquals(5000, after.holdings().get(0).shares());
    }

    @Test
    void fullCashBuyNeverSpendsMoreThanCashAfterFees(@TempDir Path homeDir) {
        var svc = new PortfolioService(new FilePortfolioRepository(homeDir));
        var before = svc.state(ACC);

        var trade = svc.apply(ACC, intent(TradeDecision.BUY, 100, "100.00"), Market.CN);

        assertNotNull(trade, "100% 现金买在有效价格下应产生成交，而不是被弱断言放过");
        assertTrue(trade.fee().add(trade.price().multiply(BigDecimal.valueOf(trade.shares())))
            .compareTo(before.cash()) <= 0, "成交额 + 费用不得超过可用现金");
        assertTrue(svc.state(ACC).cash().signum() >= 0, "虚拟组合现金不得因费用变成负数");
    }

    @Test
    void applyRejectsShareCountOverflowFromTinyPositivePrice(@TempDir Path homeDir) {
        var svc = new PortfolioService(new FilePortfolioRepository(homeDir));

        assertThrows(IllegalArgumentException.class,
            () -> svc.apply(ACC, intent(TradeDecision.BUY, 100, "0.000001"), Market.US));

        var after = svc.state(ACC);
        assertEquals(0, after.cash().compareTo(new BigDecimal("1000000")));
        assertTrue(after.holdings().isEmpty());
    }

    @Test
    void manualTradesCannotOverflowAccumulatedShareCount(@TempDir Path homeDir) {
        var svc = new PortfolioService(new FilePortfolioRepository(homeDir));
        var price = new BigDecimal("0.0000001");

        svc.recordTrade(ACC, "PENNY", "Penny", TradeSide.BUY,
            1_500_000_000, price, Market.US, "test");
        assertThrows(IllegalArgumentException.class, () ->
            svc.recordTrade(ACC, "PENNY", "Penny", TradeSide.BUY,
                1_000_000_000, price, Market.US, "overflow"));

        var after = svc.state(ACC);
        assertEquals(1_500_000_000,
            after.holdings().stream()
                .filter(h -> h.code().equals("PENNY"))
                .mapToInt(Holding::shares).sum());
        assertEquals(0, after.cash().compareTo(new BigDecimal("999850.00")),
            "被拒绝的第二笔买入不得提前扣减现金");
    }

    @Test
    void holdOrZeroPosition_isNoOp(@TempDir Path homeDir) {
        var svc = new PortfolioService(new FilePortfolioRepository(homeDir));
        assertNull(svc.apply(ACC, intent(TradeDecision.HOLD, 50, "100"), Market.CN),
            "HOLD 不成交");
        assertNull(svc.apply(ACC, intent(TradeDecision.BUY, 0, "100"), Market.CN),
            "仓位 0 不成交");
        assertTrue(svc.state(ACC).trades().isEmpty());
    }

    @Test
    void applyRejectsNonPositivePriceWithoutMutatingPortfolio(@TempDir Path homeDir) {
        var svc = new PortfolioService(new FilePortfolioRepository(homeDir));
        var before = svc.state(ACC);

        assertThrows(IllegalArgumentException.class,
            () -> svc.apply(ACC, intent(TradeDecision.BUY, 50, "0"), Market.CN));
        assertThrows(IllegalArgumentException.class,
            () -> svc.apply(ACC, intent(TradeDecision.BUY, 50, "-10"), Market.CN));

        var after = svc.state(ACC);
        assertEquals(0, before.cash().compareTo(after.cash()));
        assertTrue(after.holdings().isEmpty());
        assertTrue(after.trades().isEmpty());
    }

    @Test
    void applyRejectsNegativeAndOver100BuyPositionWithoutMutatingPortfolio(@TempDir Path homeDir) {
        var svc = new PortfolioService(new FilePortfolioRepository(homeDir));

        assertThrows(IllegalArgumentException.class,
            () -> svc.apply(ACC, intent(TradeDecision.BUY, -10, "100"), Market.CN));
        assertThrows(IllegalArgumentException.class,
            () -> svc.apply(ACC, intent(TradeDecision.BUY, 150, "100"), Market.CN));

        var after = svc.state(ACC);
        assertEquals(0, after.cash().compareTo(new BigDecimal("1000000")));
        assertTrue(after.holdings().isEmpty());
        assertTrue(after.trades().isEmpty());
    }

    @Test
    void applyNormalizesMissingTradeNameAndDateBeforePersistence(@TempDir Path homeDir) {
        var svc = new PortfolioService(new FilePortfolioRepository(homeDir));
        var missingMetadata = new TradeIntent(null, " 600519 ", null, TradeDecision.BUY,
            10, new BigDecimal("100.00"), null);

        var trade = svc.apply(ACC, missingMetadata, Market.CN);

        assertNotNull(trade);
        assertEquals("600519", trade.code());
        assertEquals("600519", trade.name());
        assertNotNull(trade.date());
        assertFalse(trade.date().isBlank());
        var reloaded = new PortfolioService(new FilePortfolioRepository(homeDir)).state(ACC);
        assertEquals(1, reloaded.trades().size());
        assertEquals("600519", reloaded.trades().getFirst().name());
    }

    @Test
    void applyRejectsMissingDecisionInsteadOfTreatingItAsSell(@TempDir Path homeDir) {
        var svc = new PortfolioService(new FilePortfolioRepository(homeDir));
        var missingDecision = new TradeIntent("2026-11-04", "600519", "贵州茅台",
            null, 50, new BigDecimal("100.00"), "测试理由");

        assertThrows(IllegalArgumentException.class,
            () -> svc.apply(ACC, missingDecision, Market.CN));
        var after = svc.state(ACC);
        assertEquals(0, after.cash().compareTo(new BigDecimal("1000000")));
        assertTrue(after.holdings().isEmpty());
        assertTrue(after.trades().isEmpty());
    }

    @Test
    void applyInfersMarketWhenCallerOmitsIt(@TempDir Path homeDir) {
        var svc = new PortfolioService(new FilePortfolioRepository(homeDir));
        var usIntent = new TradeIntent("2026-11-04", "AAPL", "Apple",
            TradeDecision.BUY, 50, new BigDecimal("200.00"), "测试理由");

        var trade = svc.apply(ACC, usIntent, null);

        assertNotNull(trade);
        assertEquals(0, trade.fee().compareTo(BigDecimal.ZERO),
            "未显式传市场时，应按代码识别 US，不能误收 A 股费用");
    }

    @Test
    void sellWithoutHolding_isNoOp(@TempDir Path homeDir) {
        var svc = new PortfolioService(new FilePortfolioRepository(homeDir));
        assertNull(svc.apply(ACC, intent(TradeDecision.SELL, 50, "100"), Market.CN),
            "无持仓卖出不成交");
    }

    /**
     * 卖出口径（2026-11-04 定）：{@code position} 是<b>现有持仓股数</b>的百分比。
     * 持 5000 股 SELL 50% = 卖 2500 股（不是按现金折算）。
     */
    @Test
    void sell_positionIsPercentageOfHolding(@TempDir Path homeDir) {
        var svc = new PortfolioService(new FilePortfolioRepository(homeDir));
        svc.apply(ACC, intent(TradeDecision.BUY, 50, "100.00"), Market.CN);
        assertEquals(5000, svc.state(ACC).holdings().get(0).shares(), "前提：建仓 5000 股");

        var sell = svc.apply(ACC, intent(TradeDecision.SELL, 50, "110.00"), Market.CN);

        assertNotNull(sell);
        assertEquals(2500, sell.shares(), "5000 股卖出 50% = 2500 股");
        assertEquals(2500, svc.state(ACC).holdings().get(0).shares(), "剩余 2500 股");
    }

    @Test
    void sell_position100_clearsHolding(@TempDir Path homeDir) {
        var svc = new PortfolioService(new FilePortfolioRepository(homeDir));
        svc.apply(ACC, intent(TradeDecision.BUY, 50, "100.00"), Market.CN);

        var sell = svc.apply(ACC, intent(TradeDecision.SELL, 100, "110.00"), Market.CN);

        assertNotNull(sell);
        assertEquals(5000, sell.shares(), "100% = 清仓");
        assertTrue(svc.state(ACC).holdings().isEmpty());
    }

    /** 仓位% 超过持仓（如 150%）按可卖数量封顶，等价于清仓，不产生负持仓。 */
    @Test
    void sell_positionBeyondHolding_isCappedAtHeld(@TempDir Path homeDir) {
        var svc = new PortfolioService(new FilePortfolioRepository(homeDir));
        svc.apply(ACC, intent(TradeDecision.BUY, 50, "100.00"), Market.CN);

        var sell = svc.apply(ACC, intent(TradeDecision.SELL, 150, "110.00"), Market.CN);

        assertNotNull(sell);
        assertEquals(5000, sell.shares(), "封顶到持仓总数");
        assertTrue(svc.state(ACC).holdings().isEmpty());
        assertTrue(svc.state(ACC).cash().signum() > 0, "现金不为负");
    }

    /** UNDERWEIGHT 与 SELL 共用卖出分支，口径一致。 */
    @Test
    void underweight_usesSameHoldingBasedSemantics(@TempDir Path homeDir) {
        var svc = new PortfolioService(new FilePortfolioRepository(homeDir));
        svc.apply(ACC, intent(TradeDecision.BUY, 50, "100.00"), Market.CN);

        var t = svc.apply(ACC, intent(TradeDecision.UNDERWEIGHT, 40, "105.00"), Market.CN);

        assertNotNull(t);
        assertEquals(2000, t.shares(), "5000 股 × 40% = 2000 股");
    }

    @Test
    void sell_repeatedlyUntilHoldingEmpties(@TempDir Path homeDir) {
        var svc = new PortfolioService(new FilePortfolioRepository(homeDir));
        svc.apply(ACC, intent(TradeDecision.BUY, 50, "100.00"), Market.CN);
        for (int i = 0; i < 20 && !svc.state(ACC).holdings().isEmpty(); i++)
            svc.apply(ACC, intent(TradeDecision.SELL, 100, "110.00"), Market.CN);
        assertTrue(svc.state(ACC).holdings().isEmpty(), "反复卖出最终必须清空持仓");
        assertTrue(svc.state(ACC).cash().compareTo(new BigDecimal("1000000")) > 0, "含浮盈，现金应高于初始");
    }

    /** US 免佣：费用为 0（与港股共用 A 股模型不同）。 */
    @Test
    void usMarket_hasNoFee(@TempDir Path homeDir) {
        var svc = new PortfolioService(new FilePortfolioRepository(homeDir));
        var trade = svc.apply(ACC, intent(TradeDecision.BUY, 50, "200.00"), Market.US);
        assertNotNull(trade);
        assertEquals(0, trade.fee().compareTo(BigDecimal.ZERO), "US 免佣");
    }

    // ── 持久化 round-trip（账户下沉后必须仍然成立，只是换个文件路径）──

    @Test
    void failedPersistenceInvalidatesMutatedInMemoryPortfolio(@TempDir Path homeDir) {
        var backing = new com.jujin.agent.quant.portfolio.InMemoryPortfolioRepository();
        var repository = new com.jujin.agent.quant.portfolio.PortfolioRepository() {
            private boolean failNextSave = true;

            @Override public PortfolioSnapshot load(String accountId) {
                return backing.load(accountId);
            }

            @Override public void save(String accountId, PortfolioSnapshot snapshot) {
                if (failNextSave) {
                    failNextSave = false;
                    throw new IllegalStateException("simulated storage failure");
                }
                backing.save(accountId, snapshot);
            }
        };
        var svc = new PortfolioService(repository);

        assertThrows(IllegalStateException.class,
            () -> svc.apply(ACC, intent(TradeDecision.BUY, 50, "100.00"), Market.CN));

        // The failed write must not remain visible as an in-memory phantom trade.
        var after = svc.state(ACC);
        assertEquals(0, after.cash().compareTo(new BigDecimal("1000000")));
        assertTrue(after.holdings().isEmpty());
        assertTrue(after.trades().isEmpty());
    }

    @Test
    void reload_preservesCashTradesHoldings(@TempDir Path homeDir) {
        var svc1 = new PortfolioService(new FilePortfolioRepository(homeDir));
        svc1.apply(ACC, intent(TradeDecision.BUY, 50, "100.00"), Market.CN);
        var before = svc1.state(ACC);

        var svc2 = new PortfolioService(new FilePortfolioRepository(homeDir)); // 同一 homeDir 重新加载
        var after = svc2.state(ACC);

        assertEquals(0, before.cash().compareTo(after.cash()), "现金必须 round-trip");
        assertEquals(before.trades().size(), after.trades().size());
        assertEquals(before.holdings().size(), after.holdings().size());
        assertEquals(before.holdings().get(0).shares(), after.holdings().get(0).shares());
    }

    // ── 缺陷 1：损坏文件 → 静默重置 → 下次写覆盖原文件 ──────────

    @Test
    void corruptFileFailsClosedAfterPreservingOriginalAndBackup(@TempDir Path homeDir) throws Exception {
        Path file = homeDir.resolve(com.jujin.agent.config.StoragePaths.accountPath(
            com.jujin.agent.storage.AccountContext.LOCAL_ID, "portfolio.json"));
        Files.createDirectories(file.getParent());
        String original = "{ 这不是合法 JSON";
        Files.writeString(file, original);

        var svc = new PortfolioService(new FilePortfolioRepository(homeDir));
        var error = assertThrows(IllegalStateException.class, () -> svc.state(ACC));

        assertTrue(error.getMessage().contains("持仓文件损坏"), error.getMessage());
        assertEquals(original, Files.readString(file), "原始损坏文件不得被覆盖");
        try (var s = Files.list(file.getParent())) {
            var backups = s.filter(p -> p.getFileName().toString().contains(".corrupt-")).toList();
            assertFalse(backups.isEmpty(), "损坏文件必须先备份");
            assertEquals(original, Files.readString(backups.getFirst()));
        }
    }

    @Test
    void saveFailureIsPropagatedInsteadOfReportedAsSuccess(@TempDir Path homeDir) throws Exception {
        Path blocker = homeDir.resolve("not-a-directory");
        Files.writeString(blocker, "file blocks creation of portfolio parent directory");
        var repository = new FilePortfolioRepository(blocker);
        var snapshot = new PortfolioSnapshot(new BigDecimal("1000000"), List.of(), List.of());

        assertThrows(IllegalStateException.class, () -> repository.save(ACC, snapshot),
            "底层原子写失败必须传播给 PortfolioService，不能伪装成成功");
    }

    // ── 缺陷 3：多 lot 估值必须按股数加权 ─────────────────────

    @Test
    void state_shouldValueHoldingsByWeightedCost_notArithmeticMean(@TempDir Path homeDir) {
        var svc = new PortfolioService(new FilePortfolioRepository(homeDir));
        // 第一笔：50% 仓位 @100 → 5000 股
        svc.apply(ACC, intent(TradeDecision.BUY, 50, "100.00"), Market.CN);
        // 第二笔：把剩余现金几乎全投 @110（仓位 100% 会按剩余现金算）
        svc.apply(ACC, intent(TradeDecision.BUY, 100, "110.00"), Market.CN);

        var holdings = svc.state(ACC).holdings();
        assertEquals(2, holdings.size(), "应有两条 lot");

        int totalShares = holdings.stream().mapToInt(Holding::shares).sum();
        BigDecimal weighted = holdings.stream()
            .map(h -> h.costBasis().multiply(BigDecimal.valueOf(h.shares())))
            .reduce(BigDecimal.ZERO, BigDecimal::add)
            .divide(BigDecimal.valueOf(totalShares), 4, java.math.RoundingMode.HALF_UP);

        BigDecimal arithmetic = holdings.stream().map(Holding::costBasis)
            .reduce(BigDecimal.ZERO, BigDecimal::add)
            .divide(BigDecimal.valueOf(holdings.size()), 2, java.math.RoundingMode.HALF_UP);

        assertNotEquals(0, weighted.compareTo(arithmetic),
            "前提：两笔 lot 的股数不同，加权与算术平均必然不同（否则本测试无意义）");

        // 持仓市值 = cash + 持仓估值；用加权口径核验 state 的 totalValue
        var st = svc.state(ACC);
        BigDecimal expectedHoldingsValue = weighted.multiply(BigDecimal.valueOf(totalShares));
        BigDecimal expectedTotal = st.cash().add(expectedHoldingsValue);

        assertTrue(st.totalValue().subtract(expectedTotal).abs().compareTo(BigDecimal.ONE) < 0,
            "缺陷 3：持仓估值必须按股数加权（当前用的是 lot 成本价算术平均），"
                + "期望约 " + expectedTotal + "，实得 " + st.totalValue());
    }

    // ── 多账户：一次只有一个在用，但切换不得串数据 ──────────

    /**
     * 切账户后写入必须落到**新账户**文件，旧账户数据保持不动。
     */
    @Test
    void switchingAccount_movesDataDomain(@TempDir Path homeDir) {
        var svc = new PortfolioService(new FilePortfolioRepository(homeDir));

        svc.apply("local", intent(TradeDecision.BUY, 50, "100.00"), Market.CN);
        var localHoldings = svc.state("local").holdings().size();
        assertTrue(localHoldings > 0);

        // family 首次访问：无持仓（不得看到 local 的）
        assertEquals(0, svc.state("family").holdings().size(), "不同账户不得看到上一账户持仓");

        svc.apply("family", intent(TradeDecision.BUY, 30, "50.00"), Market.CN);
        var familyHoldings = svc.state("family").holdings().size();
        assertTrue(familyHoldings > 0);

        // 回切：local 的持仓必须原样还在
        assertEquals(localHoldings, svc.state("local").holdings().size(), "回切后原账户持仓不变");
    }

    /**
     * 关键不变量：**数据永远落回"它被计算时的那个账户"**。
     *
     * <p>{@code execute()} 是"算 + 写"一体的临界区。账户由调用方显式传入，
     * 写路径不可能中途跟着某个全局当前账户漂走。
     */
    @Test
    void inFlightWriteTargetsTheAccountItWasComputedFor(@TempDir Path homeDir) {
        var svc = new PortfolioService(new FilePortfolioRepository(homeDir));
        svc.apply("local", intent(TradeDecision.BUY, 50, "100.00"), Market.CN);

        Path localFile = homeDir.resolve(com.jujin.agent.config.StoragePaths.accountPath(
            com.jujin.agent.storage.AccountContext.LOCAL_ID, "portfolio.json"));
        assertEquals(localFile, new FilePortfolioRepository(homeDir).file("local"), "初始应绑定 local");

        svc.state("family");
        Path familyFile = homeDir.resolve(com.jujin.agent.config.StoragePaths.accountPath(
            "family", "portfolio.json"));
        assertEquals(familyFile, new FilePortfolioRepository(homeDir).file("family"), "显式账户应切到自己的文件");
        assertEquals(localFile, new FilePortfolioRepository(homeDir).file("local"), "local 的文件路径不随 family 操作改变");
    }

    /** 两个账户的持仓文件物理隔离（同名 code 也不互相覆盖）。 */
    @Test
    void accountsHaveDistinctPortfolioFiles(@TempDir Path homeDir) {
        var svc = new PortfolioService(new FilePortfolioRepository(homeDir));

        svc.apply("local", intent(TradeDecision.BUY, 50, "100.00"), Market.CN);
        svc.apply("family", intent(TradeDecision.BUY, 80, "200.00"), Market.CN);

        Path local = new FilePortfolioRepository(homeDir).file("local");
        Path family = new FilePortfolioRepository(homeDir).file("family");
        assertNotEquals(local, family);
        assertTrue(java.nio.file.Files.exists(local));
        assertTrue(java.nio.file.Files.exists(family));
        assertTrue(svc.state("local").holdings().get(0).shares() > 0);
        assertTrue(svc.state("family").holdings().get(0).shares() > 0);
    }

    @Test
    void failedAccountReloadDoesNotCorruptPreviouslyBoundPortfolio(@TempDir Path homeDir) {
        var backing = new com.jujin.agent.quant.portfolio.InMemoryPortfolioRepository();
        var repository = new com.jujin.agent.quant.portfolio.PortfolioRepository() {
            private boolean failFamilyLoad = true;

            @Override public com.jujin.agent.quant.portfolio.PortfolioSnapshot load(String accountId) {
                if ("family".equals(accountId) && failFamilyLoad) {
                    failFamilyLoad = false;
                    throw new IllegalStateException("simulated transient read failure");
                }
                return backing.load(accountId);
            }

            @Override public void save(String accountId,
                    com.jujin.agent.quant.portfolio.PortfolioSnapshot snapshot) {
                backing.save(accountId, snapshot);
            }
        };
        var svc = new PortfolioService(repository);
        svc.apply(ACC, intent(TradeDecision.BUY, 50, "100.00"), Market.CN);
        var before = svc.state(ACC);

        assertThrows(IllegalStateException.class, () -> svc.state("family"));

        var after = svc.state(ACC);
        assertEquals(before.cash(), after.cash());
        assertEquals(before.trades(), after.trades());
        assertEquals(before.holdings(), after.holdings(),
            "失败的跨账户 reload 不得清空仍绑定账户的内存快照");
    }

    // ── helpers ─────────────────────────────────────────────

    private static TradeIntent intent(TradeDecision decision, int positionPct, String price) {
        return new TradeIntent("2026-11-04", CODE, NAME, decision, positionPct,
            new BigDecimal(price), "测试理由");
    }
}
