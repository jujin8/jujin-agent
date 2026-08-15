package com.jujin.agent.quant.backtest;

import com.jujin.agent.quant.backtest.trade.AdjustType;
import com.jujin.agent.quant.backtest.trade.DateContext;
import com.jujin.agent.quant.backtest.trade.MultiStrategyConfig;
import com.jujin.agent.quant.backtest.trade.Order;
import com.jujin.agent.quant.backtest.trade.RiskManager;
import com.jujin.agent.quant.backtest.trade.TradingStrategy;
import com.jujin.agent.quant.StrategyDef;

import java.time.LocalDate;
import java.util.*;

/**
 * 多策略信号合并器 — 实现资金分配 + 订单冲突仲裁。
 *
 * <p>每个子策略走统一的 {@link TradingStrategy#assess(DateContext)} →
 * 共享 {@link RiskManager}（单一 RiskState，止盈/槽位状态跨子策略一致），
 * 再按冲突仲裁规则合并订单。
 *
 * <h3>冲突仲裁规则</h3>
 * <ol>
 *   <li><b>卖出优先</b>: 任何策略要求卖出 → 卖出。止损和信号反转不容协商。</li>
 *   <li><b>加仓去重</b>: 同一股票已由策略 A 持仓时，策略 B 的买入被拒绝。</li>
 *   <li><b>资金分配</b>: 各策略独立运行自己的 {@link TradingStrategy#assess(com.jujin.agent.quant.backtest.trade.DateContext)}，
 *       可用现金按权重切分后传递（避免动量策略耗尽价值策略的加仓弹药）。</li>
 * </ol>
 */
public final class MultiStrategySignalProvider implements SignalProvider {

    private final MultiStrategyConfig config;
    private final Map<StrategyDef, TradingStrategy> strategies;
    private final Map<StrategyDef, ScoringSignalProvider> providers;
    private final RiskManager riskManager;

    public MultiStrategySignalProvider(MultiStrategyConfig config,
                                        Map<StrategyDef, TradingStrategy> strategies,
                                        Map<StrategyDef, ScoringSignalProvider> providers) {
        this(config, strategies, providers, new RiskManager());
    }

    /** 显式传入共享风控（多回测并发时各自独立 RiskState）。 */
    public MultiStrategySignalProvider(MultiStrategyConfig config,
                                        Map<StrategyDef, TradingStrategy> strategies,
                                        Map<StrategyDef, ScoringSignalProvider> providers,
                                        RiskManager riskManager) {
        this.config = config;
        this.strategies = strategies;
        this.providers = providers;
        this.riskManager = riskManager;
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
                : java.util.Collections.<com.jujin.agent.quant.StockScore>emptyList();

            // 策略评估 → 共享 RiskManager 执行（与单策略路径一致的止盈/槽位逻辑）
            var ctx = new DateContext(date, snapshot, holdings, strategyCash, ranked);
            var intent = strategy.assess(ctx);
            var orders = riskManager.execute(intent, ctx,
                StrategyParams.defaultsFor(def.id()).trade());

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
                        // 同日同 code 只保留一个 Adjust; REDUCE 优先于 ADD（与单策略 hasReduceToday 一致）。
                        // 历史缺陷：ADD/REDUCE 类型不同双双放行 → exitFills 按 code 键覆盖，台账/按笔统计错乱。
                        var existing = allOrders.stream()
                            .filter(prev -> prev instanceof Order.Adjust pa && pa.code().equals(a.code()))
                            .findFirst();
                        if (existing.isEmpty()) {
                            allOrders.add(a);
                        } else if (a.type() == AdjustType.REDUCE
                                   && ((Order.Adjust) existing.get()).type() == AdjustType.ADD) {
                            // 已保留 ADD、新来 REDUCE → 以 REDUCE 替换
                            allOrders.removeIf(prev -> prev instanceof Order.Adjust pa
                                && pa.code().equals(a.code()));
                            allOrders.add(a);
                        }
                        // 其余（同类型重复 / 已有 REDUCE 来 ADD）→ 忽略
                    }
                    default -> allOrders.add(o);
                }
            }
        }

        return allOrders;
    }

}
