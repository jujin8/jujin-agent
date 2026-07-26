package com.jujin.agent.backtest;

import com.jujin.agent.backtest.trade.Order;
import com.jujin.agent.backtest.trade.Order.Enter;
import com.jujin.agent.backtest.trade.Order.Exit;
import com.jujin.agent.backtest.trade.Order.Adjust;
import com.jujin.agent.backtest.trade.AdjustType;
import com.jujin.agent.data.Board;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.LocalDate;
import java.util.*;

/**
 * 组合管理器默认实现 — 持仓状态机。
 *
 * <p>职责：执行订单、扣除费用、T+1 验证、每日估值。
 * 不参与任何交易决策。
 *
 * <p><strong>生命周期：每次回测独立实例。</strong>
 * 本类持有可变会话状态（现金、持仓、当日订单），不同回测之间不能共享。
 * 因此不走 IoC 单例绑定，由调用方每次 {@code new} 独立实例。
 * 这不是设计缺陷——DiagnosisEngine 是应用级单例服务，PortfolioManager 是回测会话级状态容器，二者生命周期根本不同。
 *
 * @see PortfolioManager
 */
public final class PortfolioManagerImpl implements PortfolioManager {

    private static final Logger LOG = LoggerFactory.getLogger("com.jujin.agent.backtest");

    private double cash;
    private final double singleMaxPct;   // 单票上限(1.0=无限制)
    private final double cashBufferPct;  // 现金缓冲(0.0=无缓冲)
    private final boolean contrarian;    // true=价值逆向(恐慌时加仓)
    private final LinkedHashMap<String, Position> holdings = new LinkedHashMap<>();
    private final List<Order> todayOrders = new ArrayList<>();
    private final Map<String, PortfolioManager.ExitFill> exitFills = new HashMap<>();
    private double todayFees;

    /** 本次 apply 批次的买入指令数 — 用于等额资金分配。 */
    private transient int pendingEnterCount;
    /** 处理完退出/调仓后、买入前的可用现金 — 等额分配基数。 */
    private transient double availableForEnters;

    /** 等额分配: 按 enterCount 等分现金，每只最高限额由 singleMaxPct 控制。 */

    /** 便捷构造 — 无仓位上限，兼容旧调用方和测试。初始资金 100 万，单票 100%，无缓冲。 */
    public PortfolioManagerImpl(double initialCapital) {
        this(initialCapital, 1.0, 0.0, false);
    }

    /** 便捷构造 — 带风控上限，无逆向模式。 */
    public PortfolioManagerImpl(double initialCapital, double singleMaxPct, double cashBufferPct) {
        this(initialCapital, singleMaxPct, cashBufferPct, false);
    }

    /**
     * 全参数构造。
     *
     * @param initialCapital 初始资金（元），来自 HTTP 请求参数或 BacktestConfig
     * @param singleMaxPct  单票仓位上限，0.0~1.0 小数。调用方通过
     *                      {@code StrategyParams.defaultsFor(strategyId).trade().singleMaxPct() / 100.0} 计算
     * @param cashBufferPct 现金缓冲比例，0.0~1.0 小数。同上，来自
     *                      {@code StrategyParams.defaultsFor(strategyId).trade().cashBufferPct() / 100.0}
     * @param contrarian    true=价值逆向模式（恐慌时加仓）。当前仅 value 策略为 true，
     *                      判断逻辑 {@code "value".equals(strategyId)} 由调用方负责
     */
    public PortfolioManagerImpl(double initialCapital, double singleMaxPct,
                                 double cashBufferPct, boolean contrarian) {
        this.cash = initialCapital;
        this.singleMaxPct = singleMaxPct;
        this.cashBufferPct = cashBufferPct;
        this.contrarian = contrarian;
    }

    // ═══════════════════════════════════════════════════════════════
    // 公开 API
    // ═══════════════════════════════════════════════════════════════

    @Override
    public void apply(List<Order> orders, MarketSnapshot snapshot, BacktestConfig config) {
        apply(orders, snapshot, config, null);
    }

    @Override
    public void apply(List<Order> orders, MarketSnapshot snapshot, BacktestConfig config,
                       Map<String, Double> fillPrices) {
        todayOrders.clear();
        todayFees = 0;
        exitFills.clear();

        var feeModel = FeeModel.fromConfig(config);

        // Phase 1: 退出/调仓 — 释放现金
        for (Order o : orders) {
            switch (o) {
                case Exit  x -> applyExit(x, snapshot, config, feeModel, fillPrices);
                case Adjust a -> applyAdjust(a, snapshot, config, feeModel, fillPrices);
                default -> {}
            }
        }

        // Phase 2: 按 EntryMode 权重分配入场资金 × 市场状态系数
        int enterCount = 0;
        double totalWeight = 0;
        for (Order o : orders) {
            if (o instanceof Order.Enter e) { enterCount++; totalWeight += weight(e); }
        }
        if (enterCount > 0 && totalWeight > 0) {
            double pool = Math.min(availableCash(),
                singleMaxPct < 1.0 ? singleMaxPct * nav() * enterCount : Double.MAX_VALUE);
            double multiplier = contrarian ? deployMultiplier(snapshot) : 1.0;
            for (Order o : orders) {
                if (o instanceof Order.Enter e) {
                    pendingEnterCount = enterCount;
                    availableForEnters = pool * weight(e) / totalWeight * multiplier;
                    applyEnter(e, snapshot, config, feeModel, fillPrices);
                }
            }
            pendingEnterCount = 0;
            availableForEnters = 0;
        }
    }

    @Override
    public void revalue(MarketSnapshot snapshot) {
        for (var pos : holdings.values()) {
            double price = snapshot.price(pos.code());
            boolean suspended = snapshot.isSuspended(pos.code());
            pos.markPrice(price > 0 ? price : pos.currentPrice(), suspended);
        }
    }

    @Override
    public void updateScores(Map<String, Double> scores) {
        for (var e : scores.entrySet()) {
            var pos = holdings.get(e.getKey());
            if (pos != null) pos.updatePeakScore(e.getValue());
        }
    }

    // ── 访问器 ──────────────────────────────────────

    @Override
    public double nav() {
        double mv = 0;
        for (var pos : holdings.values()) mv += pos.marketValue();
        return cash + mv;
    }

    @Override
    public double availableCash() { return cash; }

    @Override
    public List<Position> positions() { return List.copyOf(holdings.values()); }

    @Override
    public List<Order> executedToday() { return List.copyOf(todayOrders); }

    @Override
    public Map<String, PortfolioManager.ExitFill> exitFills() { return Map.copyOf(exitFills); }

    @Override
    public double todayFees() { return todayFees; }

    @Override
    public int positionCount() { return holdings.size(); }

    @Override
    public PortfolioManager.Snapshot snapshot() {
        return new PortfolioManager.Snapshot(cash, todayFees, List.copyOf(holdings.values()),
            Map.copyOf(exitFills));
    }

    @Override
    public void restore(PortfolioManager.Snapshot snap) {
        this.cash = snap.cash();
        this.todayFees = snap.todayFees();
        this.holdings.clear();
        for (var pos : snap.positions())
            this.holdings.put(pos.code(), pos);
        this.exitFills.clear();
        this.exitFills.putAll(snap.exitFills());
    }

    // ═══════════════════════════════════════════════════════════════
    // 涨跌停检测
    // ═══════════════════════════════════════════════════════════════

    /** 涨停 */
    private boolean isLimitUp(String code, double price, MarketSnapshot snapshot) {
        if (snapshot.fallback() == null) return false;
        var prev = snapshot.fallback().closingPrice(code, snapshot.market(), snapshot.date().minusDays(1));
        if (prev.isEmpty() || prev.getAsDouble() <= 0) return false;
        double limitPct = limitPctFor(code);
        double limitPrice = Math.round(prev.getAsDouble() * (1 + limitPct) * 100) / 100.0;
        return price >= limitPrice - 0.001;
    }

    /** 跌停 */
    private boolean isLimitDown(String code, double price, MarketSnapshot snapshot) {
        if (snapshot.fallback() == null) return false;
        var prev = snapshot.fallback().closingPrice(code, snapshot.market(), snapshot.date().minusDays(1));
        if (prev.isEmpty() || prev.getAsDouble() <= 0) return false;
        double limitPct = limitPctFor(code);
        double limitPrice = Math.round(prev.getAsDouble() * (1 - limitPct) * 100) / 100.0;
        return price <= limitPrice + 0.001;
    }

    /**
     * 按股票所属板块返回涨跌幅限制比例。
     * <ul>
     *   <li>主板（600/601/603/000/001/002/003）：±10%</li>
     *   <li>创业板（300/301）：±20%</li>
     *   <li>科创板（688/689）：±20%</li>
     *   <li>北交所（8/4 开头）：±30%</li>
     * </ul>
     */
    private static double limitPctFor(String code) {
        return switch (Board.detect(code)) {
            case MAIN    -> 0.10;
            case GEM     -> 0.20;
            case STAR    -> 0.20;
            case BSE_BOARD -> 0.30;
            default      -> 0.10;
        };
    }

    // ═══════════════════════════════════════════════════════════════
    // 内部 — 订单执行
    // ═══════════════════════════════════════════════════════════════

    /**
     * 市场状态 → 入场资金倍率。
     * <p>U 形曲线: 正常=1.0, 弱市=0.75(储备弹药), 熊市=0.5(保命),
     * 极端恐慌=1.5(血溅街头→别人恐惧我贪婪)。
     */
    static double deployMultiplier(MarketSnapshot snapshot) {
        double score = snapshot.timingScore();
        double dd = snapshot.benchmarkDrawdown60d();
        if (score < 20 || dd > 0.25) return 1.5;
        if (score < 40 || dd > 0.15) return 0.5;
        if (score < 60) return 0.75;
        return 1.0;
    }

    /** EntryMode → 资金分配权重：FULL=1.0, HALF=0.5, QUARTER=0.25, SCALING=0.5。 */
    private static double weight(Order.Enter e) {
        return switch (e.mode()) {
            case FULL    -> 1.0;
            case HALF    -> 0.5;
            case QUARTER -> 0.25;
            case SCALING -> 0.5;
        };
    }

    /** 用匹配价格: 优先 fillPrices 覆盖, 否则用 snapshot.price(=收盘价)。 */
    private double priceFor(String code, MarketSnapshot snapshot, Map<String, Double> fillPrices) {
        if (fillPrices != null) {
            var p = fillPrices.get(code);
            if (p != null && p > 0) return p;
        }
        return snapshot.price(code);
    }

    private void applyEnter(Enter e, MarketSnapshot snapshot, BacktestConfig config,
                             FeeModel feeModel, Map<String, Double> fillPrices) {
        if (holdings.containsKey(e.code())) {
            LOG.debug("  跳过买入 {}({}) — 已持仓", e.code(), e.name());
            return;
        }
        double price = priceFor(e.code(), snapshot, fillPrices);
        if (price <= 0 || snapshot.isSuspended(e.code())) {
            LOG.debug("  跳过买入 {}({}) — 停牌或无收盘价", e.code(), e.name());
            return;
        }
        if (isLimitUp(e.code(), price, snapshot)) {
            LOG.debug("  跳过买入 {}({}) — 涨停无法买入", e.code(), e.name());
            return;
        }

        double cashSlice = pendingEnterCount > 0
            ? Math.max(0, Math.min(availableForEnters, availableCash()))
            : e.shares() * price;
        if (cashSlice <= 0) return;

        double fee = feeModel.calc(cashSlice, true);
        double invest = cashSlice - fee;
        if (invest <= 0) return;
        long shares = (long) Math.floor(invest / price / 100) * 100;
        if (shares < 100) {
            LOG.debug("  跳过买入 {}({}) — 不足1手(可买{}股)", e.code(), e.name(), (long)(invest / price));
            return;
        }
        double actualInvest = shares * price;
        double actualFee = feeModel.calc(actualInvest, true);
        cash -= (actualInvest + actualFee);
        todayFees += actualFee;
        var pos = new Position(e.code(), e.name(), "", shares, price,
            snapshot.date(), snapshot.date().plusDays(1), price);
        holdings.put(e.code(), pos);
        todayOrders.add(e);
        exitFills.put(e.code(), new PortfolioManager.ExitFill(e.code(), e.name(), shares, price));
        LOG.info(String.format("  买入 %s(%s) %d股 @%.2f 投入%.2f 费%.2f 剩现金%.2f [%s]",
            e.code(), e.name(), shares, price, actualInvest, actualFee, cash, e.reason()));
    }

    private void applyExit(Exit x, MarketSnapshot snapshot, BacktestConfig config,
                            FeeModel feeModel, Map<String, Double> fillPrices) {
        var pos = holdings.get(x.code());
        if (pos == null) return;

        if (snapshot.date().isBefore(pos.availableDate())) {
            LOG.debug("  跳过卖出 {} — T+1未到 (可卖日 {})", x.code(), pos.availableDate());
            return;
        }

        double price = priceFor(x.code(), snapshot, fillPrices);
        if (price <= 0) {
            LOG.debug("  跳过卖出 {} — 停牌或无收盘价", x.code());
            return;
        }
        if (isLimitDown(x.code(), price, snapshot)) {
            LOG.debug("  跳过卖出 {} — 跌停无法卖出", x.code());
            return;
        }

        double proceeds = pos.shares() * price;
        double fee = feeModel.calc(proceeds, false);
        double realizedRet = pos.avgCost() > 0 ? (price - pos.avgCost()) / pos.avgCost() : 0;
        cash += proceeds - fee;
        todayFees += fee;
        exitFills.put(x.code(), new PortfolioManager.ExitFill(x.code(), pos.name(), pos.shares(), price));
        holdings.remove(x.code());
        todayOrders.add(x);
        LOG.info(String.format("  卖出 %s(%s) %.0f股 @%.2f 得%.2f 费%.2f 收益%.1f%% 剩现金%.2f [%s]",
            x.code(), pos.name(), pos.shares(), price, proceeds, fee, realizedRet * 100, cash, x.detail()));
    }

    private void applyAdjust(Adjust a, MarketSnapshot snapshot, BacktestConfig config,
                              FeeModel feeModel, Map<String, Double> fillPrices) {
        var pos = holdings.get(a.code());
        if (pos == null || snapshot.isSuspended(a.code())) return;

        double price = priceFor(a.code(), snapshot, fillPrices);
        if (price <= 0) return;

        if (a.type() == AdjustType.ADD) {
            double additionalInvest = pos.marketValue() * a.deltaRatio();
            double fee = feeModel.calc(additionalInvest, true);
            additionalInvest -= fee;
            if (additionalInvest > availableCash()) additionalInvest = availableCash();
            if (additionalInvest <= 0) return;
            double newShares = additionalInvest / price;
            double newAvgCost = (pos.avgCost() * pos.shares() + price * newShares) / (pos.shares() + newShares);
            var updated = new Position(pos.code(), pos.name(), pos.strategyId(),
                pos.shares() + newShares, newAvgCost,
                pos.entryDate(), pos.availableDate(), price,
                pos.initialShares(), pos.monitoringCost());
            updated.bumpAddCount();
            holdings.put(pos.code(), updated);
            cash -= (additionalInvest + fee);
            todayFees += fee;
            todayOrders.add(a);
            exitFills.put(a.code(), new PortfolioManager.ExitFill(a.code(), pos.name(), newShares, price));
            LOG.info(String.format("  加仓 %s(%s) +%.0f股 @%.2f 追加%.2f 费%.2f 剩现金%.2f [%s]",
                pos.code(), pos.name(), newShares, price, additionalInvest, fee, cash, a.reason()));
        } else if (a.type() == AdjustType.REDUCE) {
            double reduceShares = pos.shares() * a.deltaRatio();
            if (reduceShares <= 0) return;
            double proceeds = reduceShares * price;
            double fee = feeModel.calc(proceeds, false);
            cash += proceeds - fee;
            todayFees += fee;
            if (pos.shares() - reduceShares <= 0) {
                holdings.remove(pos.code());
            } else {
                var updated = new Position(pos.code(), pos.name(), pos.strategyId(),
                    pos.shares() - reduceShares, pos.avgCost(),
                    pos.entryDate(), pos.availableDate(), price);
                holdings.put(pos.code(), updated);
            }
            todayOrders.add(a);
            exitFills.put(a.code(), new PortfolioManager.ExitFill(a.code(), pos.name(), -reduceShares, price));
            LOG.info(String.format("  减仓 %s(%s) -%.0f股 @%.2f 得%.2f 费%.2f 剩现金%.2f [%s]",
                pos.code(), pos.name(), reduceShares, price, proceeds, fee, cash, a.reason()));
        }
    }
}
