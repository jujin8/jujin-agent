package com.jujin.agent.quant.backtest;


import com.jujin.agent.quant.backtest.trade.Order;
import com.jujin.agent.quant.backtest.trade.Order.Enter;
import com.jujin.agent.quant.backtest.trade.Order.Exit;
import com.jujin.agent.quant.backtest.trade.Order.Adjust;
import com.jujin.agent.quant.backtest.trade.AdjustType;
import com.jujin.agent.storage.Board;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.*;
import com.jujin.agent.quant.contract.MarketSnapshot;
import com.jujin.agent.quant.contract.Position;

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

    private static final Logger LOG = LoggerFactory.getLogger("com.jujin.agent.quant.backtest");

    /** 交易记录专用 logger —— 经 freeway-logging.properties 落独立文件 logs/backtest-trade.log（买入/卖出/加仓/减仓成交记录）。 */
    private static final Logger TRADE = LoggerFactory.getLogger("com.jujin.agent.backtest.trade");

    private double cash;
    private final double singleMaxPct;   // 单票上限(1.0=无限制)
    private final double cashBufferPct;  // 现金缓冲(0.0=无缓冲)
    private final boolean contrarian;    // true=价值逆向(恐慌时加仓)
    private final SettlementModel settlement;  // T+1 结算规则（可插拔）
    private final LinkedHashMap<String, Position> holdings = new LinkedHashMap<>();
    private final List<Order> todayOrders = new ArrayList<>();
    private final Map<String, PortfolioManager.ExitFill> exitFills = new HashMap<>();
    private double todayFees;

    /** 本次 apply 批次的买入指令数 — 用于等额资金分配。 */
    private transient int pendingEnterCount;
    /** 处理完退出/调仓后、买入前的可用现金 — 等额分配基数。 */
    private transient double availableForEnters;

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
        this(initialCapital, singleMaxPct, cashBufferPct, contrarian, SettlementModel.tPlusOne());
    }

    /** 全参数构造 + 自定义结算模型（T+0 可转债等场景）。 */
    public PortfolioManagerImpl(double initialCapital, double singleMaxPct,
                                 double cashBufferPct, boolean contrarian,
                                 SettlementModel settlement) {
        this.cash = initialCapital;
        this.singleMaxPct = singleMaxPct;
        this.cashBufferPct = cashBufferPct;
        this.contrarian = contrarian;
        this.settlement = settlement;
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
        var slippage = SlippageModel.fromConfig(config);

        // Phase 1: 退出/调仓 — 释放现金
        for (Order o : orders) {
            switch (o) {
                case Exit  x -> applyExit(x, snapshot, config, feeModel, fillPrices, slippage);
                case Adjust a -> applyAdjust(a, snapshot, config, feeModel, fillPrices, slippage);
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
            // 现金缓冲落实（修复）：pool 只使用 (1−cashBufferPct) 比例的可用现金 —
            // 旧实现配置了 15%/5%/5% 却从未扣缓冲，价值/garp/aigu 实际可满仓投入。
            double pool = Math.min(availableCash() * (1.0 - cashBufferPct),
                singleMaxPct < 1.0 ? singleMaxPct * nav() * enterCount : Double.MAX_VALUE);
            double multiplier = contrarian ? deployMultiplier(snapshot) : 1.0;
            for (Order o : orders) {
                if (o instanceof Order.Enter e) {
                    pendingEnterCount = enterCount;
                    availableForEnters = pool * weight(e) / totalWeight * multiplier;
                    applyEnter(e, snapshot, config, feeModel, fillPrices, slippage);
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
    private boolean isLimitUp(String code, String name, double price, MarketSnapshot snapshot) {
        if (snapshot.fallback() == null) return false;
        var prev = snapshot.fallback().closingPrice(code, snapshot.market(), snapshot.date().minusDays(1));
        if (prev.isEmpty() || prev.getAsDouble() <= 0) return false;
        double limitPct = limitPctFor(code, name);
        double limitPrice = Math.round(prev.getAsDouble() * (1 + limitPct) * 100) / 100.0;
        return price >= limitPrice - 0.001;
    }

    /** 跌停 */
    private boolean isLimitDown(String code, String name, double price, MarketSnapshot snapshot) {
        if (snapshot.fallback() == null) return false;
        var prev = snapshot.fallback().closingPrice(code, snapshot.market(), snapshot.date().minusDays(1));
        if (prev.isEmpty() || prev.getAsDouble() <= 0) return false;
        double limitPct = limitPctFor(code, name);
        double limitPrice = Math.round(prev.getAsDouble() * (1 - limitPct) * 100) / 100.0;
        return price <= limitPrice + 0.001;
    }

    /**
     * 按股票所属板块（+ ST 状态）返回涨跌幅限制比例。
     * <ul>
     *   <li>ST/*ST：±5%</li>
     *   <li>主板（600/601/603/000/001/002/003）：±10%</li>
     *   <li>创业板（300/301）：±20%</li>
     *   <li>科创板（688/689）：±20%</li>
     *   <li>北交所（8/4 开头）：±30%</li>
     * </ul>
     */
    private static double limitPctFor(String code, String name) {
        if (name != null && (name.contains("ST") || name.contains("退"))) return 0.05;
        return switch (Board.detect(code)) {
            case MAIN    -> 0.10;
            case GEM     -> 0.20;
            case STAR    -> 0.20;
            case BSE_BOARD -> 0.30;
            default      -> 0.10;
        };
    }

    /**
     * 整手规则: 科创板 688/689 最小 200 股、1 股递增; 其余 100 股整手。
     *
     * <p>可买股数不足最小整手时返回 0（由调用方跳过）— 强买最小整手会透支现金
     * （历史缺陷：STAR 分支曾 {@code Math.max(200, s)} 强买 200 股，现金可为负、NAV 失真）。
     */
    private static long roundLot(double invest, double price, String code) {
        boolean star = Board.detect(code) == Board.STAR;
        double shares = invest / price;
        if (star) {
            long s = (long) Math.floor(shares);
            return s >= 200 ? s : 0;  // 不足 200 股 → 拒绝（跳过买入）
        }
        return (long) Math.floor(shares / 100) * 100;
    }

    // ═══════════════════════════════════════════════════════════════
    // 内部 — 订单执行
    // ═══════════════════════════════════════════════════════════════

    /**
     * 市场状态 → 入场资金倍率（价值逆向专用, contrarian=true 时生效，
     * 仅作用于<b>新开仓</b>规模；存量持仓的越跌越买由三档加仓独立执行，不看择时）。
     *
     * <p>形状是杠铃（barbell），不是单调递增 —— 以本实现为准：
     * 平静/慢牛（score≥40）1.0x 正常部署；轻度恐慌（20~40 或回撤 15%~25%）0.75x
     * 收敛新仓（下跌 early，子弹留给确认后的加仓档）；极端恐慌（score&lt;20 或回撤
     * &gt;25%）1.5x 重仓抄底。20/40 与回撤 15%/25% 分界存在跳变，timingScore 在
     * 分界附近震荡时新仓规模会 0.75x↔1.5x 跳档（有界，不影响存量）。
     */
    static double deployMultiplier(MarketSnapshot snapshot) {
        double score = snapshot.timingScore();
        double dd = snapshot.benchmarkDrawdown60d();
        if (score < 20 || dd > 0.25) return 1.5;
        if (score < 40 || dd > 0.15) return 0.75;
        if (score < 60) return 1.0;
        return 1.0;
    }

    /** EntryMode → 资金分配权重：FULL=1.0, QUARTER=0.25, SCALING=0.5。 */
    private static double weight(Order.Enter e) {
        return switch (e.mode()) {
            case FULL    -> 1.0;
            case QUARTER -> 0.25;
            case SCALING -> 0.5;
        };
    }

    /**
     * 用匹配价格: 优先 fillPrices 覆盖, 否则用 snapshot.price(=收盘价)。
     *
     * <p><strong>显式成交价注入时缺失 = 无法成交</strong>（停牌/无开盘价）→ 返回 0，
     * 不回退到收盘价 — 否则停牌股会以错误价格成交（回测引擎总是注入次日开盘价）。
     * fillPrices 为 null 时才回退收盘价（同价成交场景/测试）。
     */
    private double priceFor(String code, MarketSnapshot snapshot, Map<String, Double> fillPrices) {
        if (fillPrices != null) {
            var p = fillPrices.get(code);
            if (p != null && p > 0) return p;
            return 0;
        }
        return snapshot.price(code);
    }

    /**
     * 执行价 = 市场价经滑点调整（买入抬价/卖出压价）。
     * <p>slip_match 语义: 滑点后价位超出当日高低区间 → 不可成交（返回 0, 由引擎重排）。
     */
    private double execPrice(String code, double raw, boolean isBuy,
                             MarketSnapshot snapshot, SlippageModel slippage) {
        double price = slippage.adjustPrice(raw, isBuy);
        if (price <= 0) return 0;
        var fb = snapshot.fallback();
        if (fb != null) {
            var high = fb.highPrice(code, snapshot.market(), snapshot.date());
            var low = fb.lowPrice(code, snapshot.market(), snapshot.date());
            if (high.isPresent() && low.isPresent()
                && (price > high.getAsDouble() * 1.001 || price < low.getAsDouble() * 0.999)) {
                return 0;  // 滑点后价位超出当日区间 → 无法成交
            }
        }
        return price;
    }

    /** 成交量闸门: fallback 提供成交量且为 0（停牌/一字无成交）→ 不可成交。无数据放行。 */
    private boolean hasVolume(String code, MarketSnapshot snapshot) {
        var fb = snapshot.fallback();
        if (fb == null) return true;
        var v = fb.volume(code, snapshot.market(), snapshot.date());
        return v.isEmpty() || v.getAsDouble() > 0;
    }

    private void applyEnter(Enter e, MarketSnapshot snapshot, BacktestConfig config,
                             FeeModel feeModel, Map<String, Double> fillPrices, SlippageModel slippage) {
        if (holdings.containsKey(e.code())) {
            LOG.debug("  跳过买入 {}({}) — 已持仓", e.code(), e.name());
            return;
        }
        double raw = priceFor(e.code(), snapshot, fillPrices);
        if (raw <= 0 || snapshot.isSuspended(e.code())) {
            LOG.debug("  跳过买入 {}({}) — 停牌或无收盘价", e.code(), e.name());
            return;
        }
        if (isLimitUp(e.code(), e.name(), raw, snapshot)) {
            LOG.debug("  跳过买入 {}({}) — 涨停无法买入", e.code(), e.name());
            return;
        }
        double price = execPrice(e.code(), raw, true, snapshot, slippage);
        if (price <= 0 || !hasVolume(e.code(), snapshot)) {
            LOG.debug("  跳过买入 {}({}) — 滑点后价位无效或无成交量", e.code(), e.name());
            return;
        }

        double cashSlice = pendingEnterCount > 0
            ? Math.max(0, Math.min(availableForEnters, availableCash()))
            : e.shares() * price;
        if (cashSlice <= 0) return;

        double fee = feeModel.calc(cashSlice, true);
        double invest = cashSlice - fee;
        if (invest <= 0) return;
        long shares = roundLot(invest, price, e.code());
        long minLot = Board.detect(e.code()) == Board.STAR ? 200 : 100;
        if (shares < minLot) {
            LOG.debug("  跳过买入 {}({}) — 不足最小整手(可买{}股)", e.code(), e.name(), (long)(invest / price));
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
        TRADE.info(String.format("  买入 %s(%s) %d股 @%.2f 投入%.2f 费%.2f 剩现金%.2f [%s]",
            e.code(), e.name(), shares, price, actualInvest, actualFee, cash, e.reason()));
    }

    private void applyExit(Exit x, MarketSnapshot snapshot, BacktestConfig config,
                            FeeModel feeModel, Map<String, Double> fillPrices, SlippageModel slippage) {
        var pos = holdings.get(x.code());
        if (pos == null) return;

        if (!settlement.isSellable(pos, snapshot.date())) {
            LOG.debug("  跳过卖出 {} — T+1未到 (可卖日 {})", x.code(), pos.availableDate());
            return;
        }

        double raw = priceFor(x.code(), snapshot, fillPrices);
        if (raw <= 0) {
            LOG.debug("  跳过卖出 {} — 停牌或无收盘价", x.code());
            return;
        }
        if (isLimitDown(x.code(), pos.name(), raw, snapshot)) {
            LOG.debug("  跳过卖出 {} — 跌停无法卖出", x.code());
            return;
        }
        double price = execPrice(x.code(), raw, false, snapshot, slippage);
        if (price <= 0 || !hasVolume(x.code(), snapshot)) {
            LOG.debug("  跳过卖出 {} — 滑点后价位无效或无成交量", x.code());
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
        TRADE.info(String.format("  卖出 %s(%s) %.0f股 @%.2f 得%.2f 费%.2f 收益%.1f%% 剩现金%.2f [%s]",
            x.code(), pos.name(), pos.shares(), price, proceeds, fee, realizedRet * 100, cash, x.detail()));
    }

    private void applyAdjust(Adjust a, MarketSnapshot snapshot, BacktestConfig config,
                              FeeModel feeModel, Map<String, Double> fillPrices, SlippageModel slippage) {
        var pos = holdings.get(a.code());
        if (pos == null || snapshot.isSuspended(a.code())) return;

        double raw = priceFor(a.code(), snapshot, fillPrices);
        if (raw <= 0) return;
        if (a.type() == AdjustType.ADD && isLimitUp(a.code(), pos.name(), raw, snapshot)) return;
        if (a.type() == AdjustType.REDUCE && isLimitDown(a.code(), pos.name(), raw, snapshot)) return;
        double price = execPrice(a.code(), raw, a.type() == AdjustType.ADD, snapshot, slippage);
        if (price <= 0 || !hasVolume(a.code(), snapshot)) return;

        if (a.type() == AdjustType.ADD) {
            // 先确定“本次最多花多少现金”（含费用），再按该金额计费，最后用扣除费用后的
            // 净额买股；不能先按未钳制金额计费再把净额截到现金，否则 cash 会被扣成负数。
            double cashBefore = availableCash();
            if (cashBefore <= 0) return;
            double spend = pos.marketValue() * a.deltaRatio();
            if (spend <= 0) return;
            spend = Math.min(spend, cashBefore);
            // 单票上限钳制（与新仓一致）：三档越跌越买按底仓倍数滚加时，
            // 加仓后市值不得超过 2×singleMaxPct × NAV，否则单票滚成巨仓集中度失控。
            // 系数取 2× 而非 1× 的理由：A/B 实测 1×（+25.35%/夏普0.31）相对无约束
            // （+119.82%/夏普0.9）腰斩过狠 —— 越跌越买的复利恰是价值策略的收益主体；
            // 2× 只截极端肥尾，保留正常加仓空间。见基线记录。
            if (singleMaxPct < 1.0) {
                double room = 2 * singleMaxPct * nav() - pos.marketValue();
                if (room <= 0) return;
                double net = spend - feeModel.calc(spend, true);
                if (net > room) {
                    double lo = 0, hi = spend;
                    for (int i = 0; i < 40; i++) {
                        double mid = (lo + hi) / 2;
                        double midNet = mid - feeModel.calc(mid, true);
                        if (midNet <= room) lo = mid; else hi = mid;
                    }
                    spend = lo;
                }
            }
            double fee = feeModel.calc(spend, true);
            double additionalInvest = spend - fee;
            if (additionalInvest <= 0) return;
            double newShares = additionalInvest / price;
            double newAvgCost = (pos.avgCost() * pos.shares() + price * newShares) / (pos.shares() + newShares);
            var updated = new Position(pos.code(), pos.name(), pos.strategyId(),
                pos.shares() + newShares, newAvgCost,
                pos.entryDate(), pos.availableDate(), price,
                pos.initialShares(), pos.monitoringCost());
            updated.setAddCount(pos.addCount() + 1);  // 保留档位状态（历史缺陷：重建后恒为 1）
            holdings.put(pos.code(), updated);
            cash -= spend;
            todayFees += fee;
            todayOrders.add(a);
            exitFills.put(a.code(), new PortfolioManager.ExitFill(a.code(), pos.name(), newShares, price));
            TRADE.info(String.format("  加仓 %s(%s) +%.0f股 @%.2f 追加%.2f 费%.2f 剩现金%.2f [%s]",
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
                updated.setAddCount(pos.addCount());  // 减仓不清档位
                holdings.put(pos.code(), updated);
            }
            todayOrders.add(a);
            exitFills.put(a.code(), new PortfolioManager.ExitFill(a.code(), pos.name(), -reduceShares, price));
            TRADE.info(String.format("  减仓 %s(%s) -%.0f股 @%.2f 得%.2f 费%.2f 剩现金%.2f [%s]",
                pos.code(), pos.name(), reduceShares, price, proceeds, fee, cash, a.reason()));
        }
    }
}
