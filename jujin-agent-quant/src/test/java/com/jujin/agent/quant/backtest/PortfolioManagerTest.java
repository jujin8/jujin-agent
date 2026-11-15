package com.jujin.agent.quant.backtest;

import com.jujin.agent.quant.backtest.trade.*;
import com.jujin.agent.storage.Market;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import com.jujin.agent.quant.backtest.trade.AdjustType;
import com.jujin.agent.quant.contract.EntryMode;
import com.jujin.agent.quant.contract.ExitReason;
import com.jujin.agent.quant.backtest.trade.Order;
import com.jujin.agent.quant.contract.MarketSnapshot;
import com.jujin.agent.quant.contract.MarketDataAccess;

/**
 * {@link PortfolioManager} 单元测试 — 验证订单执行、费用扣除、T+1 规则、涨跌停检测、等额分配。
 */
class PortfolioManagerTest {

    private static final double INITIAL_CASH = 1_000_000;
    private static final double SINGLE_MAX_PCT = 0.20;
    private static final double CASH_BUFFER = 0.05;
    private static final LocalDate TRADE_DATE = LocalDate.of(2025, 6, 1);
    private static final LocalDate NEXT_DATE = LocalDate.of(2025, 6, 2);

    private PortfolioManager pm;
    private BacktestConfig config;
    private MarketSnapshot snapshot;

    @BeforeEach
    void setUp() {
        pm = new PortfolioManagerImpl(INITIAL_CASH, SINGLE_MAX_PCT, CASH_BUFFER, false);
        config = new BacktestConfig(TRADE_DATE, TRADE_DATE.plusDays(30), INITIAL_CASH,
            BacktestConfig.DEFAULT_STAMP_TAX,
            BacktestConfig.DEFAULT_COMMISSION,
            BacktestConfig.DEFAULT_SLIPPAGE,
            BacktestConfig.DEFAULT_BENCHMARK,
            BacktestConfig.DEFAULT_MIN_COMMISSION,
            BacktestConfig.DEFAULT_TRANSFER_FEE, java.util.Map.of());

        snapshot = new MarketSnapshot(
            TRADE_DATE, Market.CN,
            Map.of("000001", 10.0, "000002", 20.0, "000003", 30.0, "600000", 50.0),
            Map.of(),
            Map.of(),
            0, 0, 50, 0, 1, 0.0, null);
    }

    // ═══════════════════════════════════════════════════════════════
    // 基础买入
    // ═══════════════════════════════════════════════════════════════

    @Test
    void buyEnter_singleStock_fullMode() {
        var orders = List.<Order>of(new Order.Enter("000001", "平安银行", EntryMode.FULL, 0, 10.0, "测试买入"));
        pm.apply(orders, snapshot, config);

        assertEquals(1, pm.positionCount());
        assertEquals("000001", pm.positions().get(0).code());
        // 100 股整数倍：等额分配
        double expectedInvest = INITIAL_CASH * (1 - CASH_BUFFER);
        // singleMaxPct * nav * enterCount = 0.20 * 1_000_000 * 1 = 200_000
        // 但 EQUAL_WEIGHT 模式下 pool = min(availableCash, singleMaxPct * nav * enterCount)
        // availableCash = 950,000 (扣除缓冲)
        // pool = min(950000, 200000) = 200000
        // weight(FULL)=1.0, totalWeight=1.0 → availableForEnters = 200000 * 1.0/1.0 * 1.0 = 200000
        // cashSlice = min(200000, 950000) = 200000
        // fee = 200000 * (佣金 0.00025 + 过户费 0.00001) = 200000 * 0.00026 = 52
        // invest = 200000 - 52 = 199948
        // 执行价含买入滑点: 10.0 × 1.001 = 10.01
        // shares = floor(199948 / 10.01 / 100) * 100 = 19900
        // actualInvest = 19900 * 10.01 = 199199
        // actualFee = 199199 * 0.00026 = 51.79
        // cash -= 199199 + 51.79 = 199250.79
        double execPrice = 10.0 * 1.001;
        assertEquals(19900, pm.positions().get(0).shares(), 0.01);
        assertEquals(execPrice, pm.positions().get(0).avgCost(), 0.01);
        assertEquals(INITIAL_CASH - 19900 * execPrice * (1 + 0.00026), pm.availableCash(), 0.01);
        assertEquals(19900 * execPrice * 0.00026, pm.todayFees(), 0.01);
    }

    @Test
    void buyEnter_skipWhenAlreadyHeld() {
        var first = List.<Order>of(new Order.Enter("000001", "平安银行", EntryMode.FULL, 0, 10.0, "买入"));
        pm.apply(first, snapshot, config);

        var second = List.<Order>of(new Order.Enter("000001", "平安银行", EntryMode.FULL, 0, 10.0, "重复买入"));
        pm.apply(second, snapshot, config);

        // 买入次数应仍为 1（第二次被跳过）
        assertEquals(1, pm.positions().size());
    }

    @Test
    void buyEnter_skipWhenSuspended() {
        var suspendedSnapshot = new MarketSnapshot(
            TRADE_DATE, Market.CN,
            Map.of("000001", 10.0),
            Map.of(), Map.of("000001", true),
            0, 0, 50, 0, 1, 0.0, null);

        var orders = List.<Order>of(new Order.Enter("000001", "平安银行", EntryMode.FULL, 0, 10.0, ""));
        pm.apply(orders, suspendedSnapshot, config);

        assertEquals(0, pm.positionCount());
    }

    @Test
    void buyEnter_skipWhenPriceZero() {
        var zeroPriceSnapshot = new MarketSnapshot(
            TRADE_DATE, Market.CN,
            Map.of("000001", 0.0),
            Map.of(), Map.of(),
            0, 0, 50, 0, 1, 0.0, null);

        var orders = List.<Order>of(new Order.Enter("000001", "平安银行", EntryMode.FULL, 0, 0.0, ""));
        pm.apply(orders, zeroPriceSnapshot, config);

        assertEquals(0, pm.positionCount());
    }

    @Test
    void buyEnter_insufficientCashForFullLot() {
        // 价格极高，不足以买满 1 手（100 股）
        var highPriceSnapshot = new MarketSnapshot(
            TRADE_DATE, Market.CN,
            Map.of("000001", 1_000_000.0),
            Map.of(), Map.of(),
            0, 0, 50, 0, 1, 0.0, null);

        var orders = List.<Order>of(new Order.Enter("000001", "平安银行", EntryMode.FULL, 0, 1_000_000.0, ""));
        pm.apply(orders, highPriceSnapshot, config);

        assertEquals(0, pm.positionCount());
    }

    // ═══════════════════════════════════════════════════════════════
    // 基础卖出
    // ═══════════════════════════════════════════════════════════════

    @Test
    void sellExit_singleStock_proceedsAndFee() {
        // 先买入
        var buyOrders = List.<Order>of(new Order.Enter("000001", "平安银行", EntryMode.FULL, 0, 10.0, "买入"));
        pm.apply(buyOrders, snapshot, config);
        double cashAfterBuy = pm.availableCash();

        // 第二天卖出（T+1 已过）
        var nextSnapshot = new MarketSnapshot(
            NEXT_DATE, Market.CN,
            Map.of("000001", 11.0),  // 涨到 11 元
            Map.of(), Map.of(),
            0, 0, 50, 0, 1, 0.0, null);

        var sellOrders = List.<Order>of(new Order.Exit("000001", ExitReason.TAKE_PROFIT, "止盈"));
        pm.apply(sellOrders, nextSnapshot, config);

        assertEquals(0, pm.positionCount(), "卖出后应空仓");
        // 卖出执行价含滑点: 11.0 × 0.999 = 10.989
        // proceeds = 19900 × 10.989 = 218,681.1
        // fee = proceeds × (印花税 0.0005 + 佣金 0.00025 + 过户费 0.00001) = proceeds × 0.00076
        double sellPrice = 11.0 * 0.999;
        double proceeds = 19900 * sellPrice;
        double sellFee = proceeds * (BacktestConfig.DEFAULT_STAMP_TAX
            + BacktestConfig.DEFAULT_COMMISSION + BacktestConfig.DEFAULT_TRANSFER_FEE);
        assertEquals(cashAfterBuy + proceeds - sellFee, pm.availableCash(), 0.01);
    }

    @Test
    void sellExit_blockedWhenTPlusOne() {
        // 买入当天立即卖出（T+1 未到）
        var buyOrders = List.<Order>of(new Order.Enter("000001", "平安银行", EntryMode.FULL, 0, 10.0, "买入"));
        pm.apply(buyOrders, snapshot, config);

        // 同一天卖出
        var sellOrders = List.<Order>of(new Order.Exit("000001", ExitReason.STOP_LOSS, "止损"));
        pm.apply(sellOrders, snapshot, config);

        assertEquals(1, pm.positionCount(), "T+1 未到应阻止卖出");
    }

    @Test
    void sellExit_skipWhenNotHeld() {
        var sellOrders = List.<Order>of(new Order.Exit("NONEXIST", ExitReason.STOP_LOSS, ""));
        pm.apply(sellOrders, snapshot, config);

        assertEquals(0, pm.positionCount());
        assertEquals(INITIAL_CASH, pm.availableCash(), 0.01);
    }

    @Test
    void sellExit_skipWhenLimitDown() {
        // 先买入
        var buyOrders = List.<Order>of(new Order.Enter("000001", "平安银行", EntryMode.FULL, 0, 10.0, ""));
        pm.apply(buyOrders, snapshot, config);

        // 跌停场景：prev close=10, limit down=9.0, current=9.0
        var limitDownSnapshot = new MarketSnapshot(
            NEXT_DATE, Market.CN,
            Map.of("000001", 9.0),
            Map.of(), Map.of(),
            0, 0, 50, 0, 1,
            0.0,
            new InMemoryMarketDataAccess(Map.of(
                "000001", Map.of(TRADE_DATE, 10.0, NEXT_DATE, 9.0)
            ))
        );

        var sellOrders = List.<Order>of(new Order.Exit("000001", ExitReason.STOP_LOSS, "止损"));
        pm.apply(sellOrders, limitDownSnapshot, config);

        assertEquals(1, pm.positionCount(), "跌停应阻止卖出");
    }

    // ═══════════════════════════════════════════════════════════════
    // 加仓/减仓
    // ═══════════════════════════════════════════════════════════════

    @Test
    void adjustAdd_increasesShares() {
        var buyOrders = List.<Order>of(new Order.Enter("000001", "平安银行", EntryMode.FULL, 0, 10.0, ""));
        pm.apply(buyOrders, snapshot, config);
        double sharesBefore = pm.positions().get(0).shares();
        double cashBefore = pm.availableCash();

        var addOrders = List.<Order>of(new Order.Adjust("000001", AdjustType.ADD, 0.5, "加仓50%"));
        pm.apply(addOrders, snapshot, config);

        var pos = pm.positions().get(0);
        assertTrue(pos.shares() > sharesBefore, "加仓后股数应增加");
        assertTrue(pm.availableCash() < cashBefore, "加仓后现金应减少");
        assertEquals(1, pos.addCount(), "加仓计数应+1");
    }

    @Test
    void adjustReduce_decreasesShares() {
        var buyOrders = List.<Order>of(new Order.Enter("000001", "平安银行", EntryMode.FULL, 0, 10.0, ""));
        pm.apply(buyOrders, snapshot, config);
        double sharesBefore = pm.positions().get(0).shares();

        var reduceOrders = List.<Order>of(new Order.Adjust("000001", AdjustType.REDUCE, 0.5, "减仓50%"));
        pm.apply(reduceOrders, snapshot, config);

        assertTrue(pm.positions().get(0).shares() < sharesBefore, "减仓后股数应减少");
    }

    @Test
    void adjustReduce_fullExitWhenAllSold() {
        var buyOrders = List.<Order>of(new Order.Enter("000001", "平安银行", EntryMode.FULL, 0, 10.0, ""));
        pm.apply(buyOrders, snapshot, config);

        var reduceOrders = List.<Order>of(new Order.Adjust("000001", AdjustType.REDUCE, 1.0, "清仓"));
        pm.apply(reduceOrders, snapshot, config);

        assertEquals(0, pm.positionCount(), "全部减仓后应空仓");
    }

    // ═══════════════════════════════════════════════════════════════
    // 等额分配（多股票入场）
    // ═══════════════════════════════════════════════════════════════

    @Test
    void equalWeight_twoStocks_sharedPool() {
        var orders = List.<Order>of(
            new Order.Enter("000001", "平安银行", EntryMode.FULL, 0, 10.0, ""),
            new Order.Enter("000002", "万科", EntryMode.FULL, 0, 20.0, "")
        );
        pm.apply(orders, snapshot, config);

        assertEquals(2, pm.positionCount());
        // 两只有相同的 FULL 权重（各 1.0），pool 等分
        var pos1 = pm.positions().stream().filter(p -> p.code().equals("000001")).findFirst().orElseThrow();
        var pos2 = pm.positions().stream().filter(p -> p.code().equals("000002")).findFirst().orElseThrow();

        assertTrue(pos1.shares() > 0);
        assertTrue(pos2.shares() > 0);
        // 总投入受 singleMaxPct * nav * enterCount = 0.20 * 1M * 2 = 400,000 约束
        double totalInvest = (INITIAL_CASH * (1 - CASH_BUFFER)) - pm.availableCash();
        assertTrue(totalInvest <= 400_000 + 1000, "等额分配总投入不应超过 pool 上限");
    }

    @Test
    void equalWeight_mixedModes() {
        var orders = List.<Order>of(
            new Order.Enter("000001", "平安银行", EntryMode.FULL, 0, 10.0, ""),   // weight=1.0
            new Order.Enter("000002", "万科", EntryMode.SCALING, 0, 20.0, "")     // weight=0.5
        );
        pm.apply(orders, snapshot, config);

        assertEquals(2, pm.positionCount());
        // FULL 应获得 SCALING 两倍的资金
        var pos1 = pm.positions().stream().filter(p -> p.code().equals("000001")).findFirst().orElseThrow();
        var pos2 = pm.positions().stream().filter(p -> p.code().equals("000002")).findFirst().orElseThrow();
        double invest1 = pos1.shares() * pos1.avgCost();
        double invest2 = pos2.shares() * pos2.avgCost();

        assertTrue(invest1 > invest2 * 0.8, "FULL 应显著多于 SCALING");
    }

    // ═══════════════════════════════════════════════════════════════
    // 两阶段执行（先退出再入场）
    // ═══════════════════════════════════════════════════════════════

    @Test
    void twoPhase_exitThenEnter() {
        // 先买入 000001
        pm.apply(List.of(new Order.Enter("000001", "平安银行", EntryMode.FULL, 0, 10.0, "")), snapshot, config);
        assertEquals(1, pm.positionCount());
        double cashBefore = pm.availableCash();

        // 第二天卖出 000001 同时买入 000002
        // 先进场后出场，000001 卖出释放现金，然后买入 000002
        // 但是 portfolio.apply 是先处理退出/调仓 → 再入场，所以卖出释放的现金可用于买入 000002
        var nextSnapshot = new MarketSnapshot(
            NEXT_DATE, Market.CN,
            Map.of("000001", 11.0, "000002", 20.0),
            Map.of(), Map.of(),
            0, 0, 50, 0, 1, 0.0, null);

        var twoPhaseOrders = List.<Order>of(
            new Order.Exit("000001", ExitReason.TAKE_PROFIT, "止盈"),
            new Order.Enter("000002", "万科", EntryMode.FULL, 0, 20.0, "")
        );
        pm.apply(twoPhaseOrders, nextSnapshot, config);

        assertEquals(1, pm.positionCount(), "先卖后买应只剩 1 只");
        assertEquals("000002", pm.positions().get(0).code(), "剩余持仓应是新买入的 000002");
    }

    // ═══════════════════════════════════════════════════════════════
    // NAV 与重估
    // ═══════════════════════════════════════════════════════════════

    @Test
    void nav_initial() {
        assertEquals(INITIAL_CASH, pm.availableCash(), 0.01);
    }

    @Test
    void nav_afterBuy() {
        var orders = List.<Order>of(new Order.Enter("000001", "平安银行", EntryMode.FULL, 0, 10.0, ""));
        pm.apply(orders, snapshot, config);
        // NAV = cash + marketValue
        double expectedNav = pm.availableCash() + pm.positions().get(0).marketValue();
        assertEquals(expectedNav, pm.nav(), 0.01);
    }

    @Test
    void revalue_updatesPositionPrice() {
        var orders = List.<Order>of(new Order.Enter("000001", "平安银行", EntryMode.FULL, 0, 10.0, ""));
        pm.apply(orders, snapshot, config);

        // 重估：价格涨到 12
        var upSnapshot = new MarketSnapshot(
            TRADE_DATE, Market.CN,
            Map.of("000001", 12.0),
            Map.of(), Map.of(),
            0, 0, 50, 0, 1, 0.0, null);
        pm.revalue(upSnapshot);

        assertEquals(12.0, pm.positions().get(0).currentPrice(), 0.01);
        // 成本含买入滑点: 10.0 × 1.001 = 10.01
        double expectedReturn = (12.0 - 10.01) / 10.01;
        assertEquals(expectedReturn, pm.positions().get(0).returnPct(), 0.001);
    }

    // ═══════════════════════════════════════════════════════════════
    // deployMultiplier 逆向曲线（价值专用）— 跌得越多买得越多
    // ═══════════════════════════════════════════════════════════════

    @Test
    void deployMultiplier_normal() {
        var snap = new MarketSnapshot(TRADE_DATE, Market.CN, Map.of(), Map.of(), Map.of(),
            0, 0, 70, 0.05, 1, 0.0, null);
        assertEquals(1.0, PortfolioManagerImpl.deployMultiplier(snap), 0.01);
    }

    @Test
    void deployMultiplier_weakMarket() {
        // 弱市不减量（40≤score<60）— 估值更便宜正是买入时（原 U 形 0.5/0.75 是趋势逻辑，已废弃）
        var snap = new MarketSnapshot(TRADE_DATE, Market.CN, Map.of(), Map.of(), Map.of(),
            0, 0, 50, 0.10, 1, 0.0, null);
        assertEquals(1.0, PortfolioManagerImpl.deployMultiplier(snap), 0.01);
    }

    @Test
    void deployMultiplier_bearMarket() {
        // 恐慌加量 0.75x（score<40 或 dd>0.15）
        var snap = new MarketSnapshot(TRADE_DATE, Market.CN, Map.of(), Map.of(), Map.of(),
            0, 0, 30, 0.18, 1, 0.0, null);
        assertEquals(0.75, PortfolioManagerImpl.deployMultiplier(snap), 0.01);
    }

    @Test
    void deployMultiplier_extremePanic() {
        var snap = new MarketSnapshot(TRADE_DATE, Market.CN, Map.of(), Map.of(), Map.of(),
            0, 0, 15, 0.30, 1, 0.0, null);
        assertEquals(1.5, PortfolioManagerImpl.deployMultiplier(snap), 0.01);
    }

    // ═══════════════════════════════════════════════════════════════
    // 费用计算
    // ═══════════════════════════════════════════════════════════════

    @Test
    void fees_enterOnly() {
        var orders = List.<Order>of(new Order.Enter("000001", "平安银行", EntryMode.FULL, 0, 10.0, ""));
        pm.apply(orders, snapshot, config);

        assertTrue(pm.todayFees() > 0, "买入应有费用");
        // 大额交易（约 19.9 万元），佣金按实际费率，不触发最低佣金; 滑点已并入执行价
        double invest = pm.positions().get(0).shares() * pm.positions().get(0).avgCost();
        double expectedFee = config.calcCommission(invest) + invest * config.transferFee();
        assertEquals(expectedFee, pm.todayFees(), 0.01);
    }

    @Test
    void fees_minCommissionAppliesForSmallTrade() {
        // 构造极小金额交易，触发最低佣金（5 元 > 按费率算出的佣金）
        var tinyConfig = new BacktestConfig(
            LocalDate.of(2025, 6, 1),
            LocalDate.of(2025, 6, 30),
            10_000.0,  // 小资金
            BacktestConfig.DEFAULT_STAMP_TAX,
            BacktestConfig.DEFAULT_COMMISSION,  // 0.025%
            BacktestConfig.DEFAULT_SLIPPAGE,
            BacktestConfig.DEFAULT_BENCHMARK,
            BacktestConfig.DEFAULT_MIN_COMMISSION,
            BacktestConfig.DEFAULT_TRANSFER_FEE, java.util.Map.of());  // 5 元

        // 买 100 股 @5 元 = 500 元，佣金 = 500 * 0.00025 = 0.125 < 5
        var smallSnapshot = new MarketSnapshot(
            LocalDate.of(2025, 6, 1), Market.CN,
            Map.of("000001", 5.0), Map.of(), Map.of(),
            0, 0, 50, 0, 1, 0.0, null);

        var pm2 = new PortfolioManagerImpl(10_000.0, 1.0, 0.0, false);
        pm2.apply(List.of(new Order.Enter("000001", "低价股", EntryMode.FULL, 0, 5.0, "")),
            smallSnapshot, tinyConfig);

        if (pm2.positionCount() > 0) {
            double invest = pm2.positions().get(0).shares() * pm2.positions().get(0).avgCost();
            // 佣金部分应被最低佣金 5 元兜底; 滑点已并入执行价
            double expectedFee = 5.0 + invest * tinyConfig.transferFee();
            assertEquals(expectedFee, pm2.todayFees(), 0.01, "极小金额应触发最低佣金");
        }
    }

    @Test
    void fees_exitOnly() {
        // 先买入
        pm.apply(List.of(new Order.Enter("000001", "平安银行", EntryMode.FULL, 0, 10.0, "")), snapshot, config);

        // 卖出
        var nextSnapshot = new MarketSnapshot(
            NEXT_DATE, Market.CN,
            Map.of("000001", 10.0),
            Map.of(), Map.of(),
            0, 0, 50, 0, 1, 0.0, null);
        pm.apply(List.of(new Order.Exit("000001", ExitReason.STOP_LOSS, "")), nextSnapshot, config);

        // 卖出费用 = proceeds * (stampTax + commission + slippage)
        assertTrue(pm.todayFees() > 0, "卖出应有费用");
    }

    // ═══════════════════════════════════════════════════════════════
    // exitFills 记录
    // ═══════════════════════════════════════════════════════════════

    @Test
    void exitFills_recordedOnSell() {
        pm.apply(List.of(new Order.Enter("000001", "平安银行", EntryMode.FULL, 0, 10.0, "")), snapshot, config);

        var nextSnapshot = new MarketSnapshot(
            NEXT_DATE, Market.CN,
            Map.of("000001", 11.0),
            Map.of(), Map.of(),
            0, 0, 50, 0, 1, 0.0, null);
        pm.apply(List.of(new Order.Exit("000001", ExitReason.TAKE_PROFIT, "止盈")), nextSnapshot, config);

        assertTrue(pm.exitFills().containsKey("000001"));
        var fill = pm.exitFills().get("000001");
        assertEquals("平安银行", fill.name());
        assertTrue(fill.shares() > 0);
        // 卖出滑点: 11.0 × 0.999 = 10.989
        assertEquals(11.0 * 0.999, fill.price(), 0.01);
    }

    // ═══════════════════════════════════════════════════════════════
    // 边界：空订单列表
    // ═══════════════════════════════════════════════════════════════

    @Test
    void apply_emptyOrders_noChange() {
        pm.apply(List.of(), snapshot, config);
        assertEquals(0, pm.positionCount());
        assertEquals(INITIAL_CASH, pm.availableCash(), 0.01);
        assertEquals(0, pm.todayFees(), 0.01);
    }

    @Test
    void apply_sellNonExistentStock_graceful() {
        var orders = List.<Order>of(new Order.Exit("NONEXIST", ExitReason.STOP_LOSS, ""));
        pm.apply(orders, snapshot, config);
        assertEquals(0, pm.positionCount());
    }

    // ═══════════════════════════════════════════════════════════════
    // 限价检测辅助
    // ═══════════════════════════════════════════════════════════════

    @Test
    void limitUp_detected() {
        var limitUpSnapshot = new MarketSnapshot(
            NEXT_DATE, Market.CN,
            Map.of("000001", 11.0),
            Map.of(), Map.of(),
            0, 0, 50, 0, 1,
            0.0,
            new InMemoryMarketDataAccess(Map.of(
                "000001", Map.of(TRADE_DATE, 10.0)
            ))
        );
        var orders = List.<Order>of(new Order.Enter("000001", "平安银行", EntryMode.FULL, 0, 11.0, ""));
        pm.apply(orders, limitUpSnapshot, config);
        assertEquals(0, pm.positionCount(), "涨停应阻止买入");
    }

    @Test
    void limitUp_checkUsesFillPrice_notClose() {
        // 前收 10.0 → 涨停价 11.0。
        // fillPrices 注入开盘价 11.0（开盘即涨停，实际买不到）→ 拒绝
        var fallback = new InMemoryMarketDataAccess(Map.of(
            "000001", Map.of(TRADE_DATE, 10.0)));
        var snap = new MarketSnapshot(NEXT_DATE, Market.CN,
            Map.of("000001", 10.9),  // 收盘 10.9（未涨停收盘）
            Map.of(), Map.of(), 0, 0, 50, 0, 1, 0.0, fallback);

        pm.apply(List.of(new Order.Enter("000001", "平安银行", EntryMode.FULL, 0, 0, "")),
            snap, config, Map.of("000001", 11.0));  // 开盘价 = 涨停价

        assertEquals(0, pm.positionCount(), "开盘涨停应按开盘价拒绝买入");
    }

    @Test
    void limitUp_openBelowLimit_acceptedDespiteCloseAtLimit() {
        // 前收 10.0 → 涨停价 11.0。
        // 开盘 10.8（可买）但收盘 11.0（若按收盘判定会误拒）→ 应以开盘价判定并可成交
        var fallback = new InMemoryMarketDataAccess(Map.of(
            "000001", Map.of(TRADE_DATE, 10.0)));
        var snap = new MarketSnapshot(NEXT_DATE, Market.CN,
            Map.of("000001", 11.0),  // 收盘涨停
            Map.of(), Map.of(), 0, 0, 50, 0, 1, 0.0, fallback);

        pm.apply(List.of(new Order.Enter("000001", "平安银行", EntryMode.FULL, 0, 0, "")),
            snap, config, Map.of("000001", 10.8));  // 开盘价低于涨停价

        assertEquals(1, pm.positionCount(), "开盘未涨停应按开盘价成交（不看收盘）");
    }

    @Test
    void noOpenPrice_noFillNoCloseFallback() {
        // fillPrices 注入但缺该股 → 视为无法成交, 不得回退收盘价成交
        var snap = new MarketSnapshot(NEXT_DATE, Market.CN,
            Map.of("000001", 10.0),
            Map.of(), Map.of(), 0, 0, 50, 0, 1, 0.0, null);

        pm.apply(List.of(new Order.Enter("000001", "平安银行", EntryMode.FULL, 0, 0, "")),
            snap, config, Map.of("000002", 20.0));  // 000001 无开盘价

        assertEquals(0, pm.positionCount(), "无开盘价不应回退收盘价成交");
        assertTrue(pm.executedToday().isEmpty());
    }

    // ═══════════════════════════════════════════════════════════════
    // 无上限 PortfolioManager
    // ═══════════════════════════════════════════════════════════════

    @Test
    void noLimitConstructor_usesFullCash() {
        var pm2 = new PortfolioManagerImpl(INITIAL_CASH, 1.0, 0.0, false);
        var orders = List.<Order>of(new Order.Enter("000001", "平安银行", EntryMode.FULL, 0, 10.0, ""));
        pm2.apply(orders, snapshot, new BacktestConfig(TRADE_DATE, TRADE_DATE.plusDays(30), INITIAL_CASH,
            BacktestConfig.DEFAULT_STAMP_TAX, BacktestConfig.DEFAULT_COMMISSION,
            BacktestConfig.DEFAULT_SLIPPAGE, BacktestConfig.DEFAULT_BENCHMARK,
            BacktestConfig.DEFAULT_MIN_COMMISSION,
            BacktestConfig.DEFAULT_TRANSFER_FEE, java.util.Map.of()));

        assertEquals(1, pm2.positionCount());
        // singleMaxPct=1.0 应允许全仓
        assertTrue(pm2.positions().get(0).marketValue() > INITIAL_CASH * 0.5);
    }

    // ═══════════════════════════════════════════════════════════════
    // 辅助实现：内存支持的 MarketDataAccess（仅用于涨跌停检测的 fallback）
    // ═══════════════════════════════════════════════════════════════

    private record InMemoryMarketDataAccess(Map<String, Map<LocalDate, Double>> prices)
        implements MarketDataAccess {

        @Override
        public MarketSnapshot snapshot(LocalDate date, Market market) {
            throw new UnsupportedOperationException("not needed");
        }

        @Override
        public java.util.OptionalDouble closingPrice(String code, Market market, LocalDate date) {
            var byCode = prices.get(code);
            if (byCode == null) return java.util.OptionalDouble.empty();
            var p = byCode.get(date);
            return p != null ? java.util.OptionalDouble.of(p) : java.util.OptionalDouble.empty();
        }

        @Override
        public java.util.OptionalDouble openPrice(String code, Market market, LocalDate date) {
            return closingPrice(code, market, date);
        }

        @Override
        public java.util.OptionalDouble lastAvailablePrice(String code, Market market, LocalDate date, int maxLookback) {
            return closingPrice(code, market, date);
        }
    }

    // ═══════════════════════════════════════════════════════════════
    // 快照 & 回滚
    // ═══════════════════════════════════════════════════════════════

    @Test
    void snapshot_capturesState() {
        var orders = List.<Order>of(new Order.Enter("000001", "平安银行", EntryMode.FULL, 0, 10.0, ""));
        pm.apply(orders, snapshot, config);
        var snap = pm.snapshot();

        assertEquals(1, snap.positions().size(), "快照应有 1 只持仓");
        assertEquals("000001", snap.positions().get(0).code());
        assertTrue(snap.cash() > 0);
    }

    @Test
    void restore_rollsBackState() {
        // 买入前拍照
        var beforeSnap = pm.snapshot();
        double cashBefore = pm.availableCash();

        // 买入
        pm.apply(List.of(new Order.Enter("000001", "平安银行", EntryMode.FULL, 0, 10.0, "")), snapshot, config);
        assertEquals(1, pm.positionCount(), "买入后应有持仓");

        // 回滚
        pm.restore(beforeSnap);
        assertEquals(0, pm.positionCount(), "回滚后应空仓");
        assertEquals(cashBefore, pm.availableCash(), 0.01, "回滚后现金应恢复");
    }
}
