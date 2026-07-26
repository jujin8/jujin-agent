package com.jujin.agent.backtest;

import com.jujin.agent.backtest.trade.MultiStrategyConfig;
import com.jujin.agent.backtest.trade.Order;
import com.jujin.agent.backtest.trade.TradingStrategy;
import com.jujin.agent.strategy.StrategyDef;

import java.time.LocalDate;
import java.util.*;

/**
 * 多策略信号合并器 — 实现资金分配 + 订单冲突仲裁。
 *
 * <h3>冲突仲裁规则</h3>
 * <ol>
 *   <li><b>卖出优先</b>: 任何策略要求卖出 → 卖出。止损和信号反转不容协商。</li>
 *   <li><b>加仓去重</b>: 同一股票已由策略 A 持仓时，策略 B 的买入被拒绝。</li>
 *   <li><b>资金分配</b>: 各策略独立运行自己的 {@link TradingStrategy#evaluate()}，
 *       但可用现金按权重切分后传递（避免动量策略耗尽价值策略的加仓弹药）。</li>
 * </ol>
 */
public final class MultiStrategySignalProvider implements SignalProvider {

    private final MultiStrategyConfig config;
    private final Map<StrategyDef, TradingStrategy> strategies;
    private final Map<StrategyDef, ScoringSignalProvider> providers;

    public MultiStrategySignalProvider(MultiStrategyConfig config,
                                        Map<StrategyDef, TradingStrategy> strategies,
                                        Map<StrategyDef, ScoringSignalProvider> providers) {
        this.config = config;
        this.strategies = strategies;
        this.providers = providers;
    }

    @Override
    public String strategyId() { return "multi-" + config.style(); }

    @Override
    public List<Order> evaluate(LocalDate date, MarketSnapshot snapshot,
                                 List<Position> holdings, double availableCash) {
        var allOrders = new ArrayList<Order>();
        var allEnterCodes = new HashSet<String>();   // 防止多策略重复买入同一股票
        var existingCodes = new HashSet<String>();   // 已有持仓的股票
        holdings.forEach(p -> existingCodes.add(p.code()));

        for (var entry : config.allocations().entrySet()) {
            StrategyDef def = entry.getKey();
            double weight = entry.getValue();

            var strategy = strategies.get(def);
            var provider = providers.get(def);
            if (strategy == null) continue;

            // 按权重分配现金（保留至少 10% 为公共池）
            double strategyCash = availableCash * weight * 0.9;

            // 获取评分（有 provider 时获取，无则空列表）
            var ranked = provider != null ? provider.getScores(date)
                : java.util.Collections.<com.jujin.agent.strategy.StockScore>emptyList();

            // 策略评估
            var orders = strategy.evaluate(date, snapshot, holdings, strategyCash, ranked);

            // 合并订单
            for (Order o : orders) {
                switch (o) {
                    case Order.Enter e -> {
                        if (allEnterCodes.contains(e.code()) || existingCodes.contains(e.code()))
                            continue;  // 去重
                        allOrders.add(e);
                        allEnterCodes.add(e.code());
                    }
                    case Order.Exit x -> {
                        // 卖出优先 — 检查是否已有同一股票的卖出订单
                        boolean alreadyExiting = allOrders.stream().anyMatch(
                            prev -> prev instanceof Order.Exit px && px.code().equals(x.code()));
                        if (!alreadyExiting) {
                            allOrders.add(x);
                        }
                    }
                    case Order.Adjust a -> {
                        // 加仓/减仓不重复
                        boolean already = allOrders.stream().anyMatch(
                            prev -> prev instanceof Order.Adjust pa && pa.code().equals(a.code())
                                && pa.type() == a.type());
                        if (!already) allOrders.add(a);
                    }
                    default -> allOrders.add(o);
                }
            }
        }

        return allOrders;
    }

}
