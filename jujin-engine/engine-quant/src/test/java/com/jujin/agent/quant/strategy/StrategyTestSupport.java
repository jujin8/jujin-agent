package com.jujin.agent.quant.strategy;

import com.jujin.agent.quant.contract.StrategyParams;
import com.jujin.agent.quant.contract.StockScore;

import java.util.List;
import com.jujin.agent.quant.backtest.ScoringSignalProvider;
import com.jujin.agent.quant.contract.DateContext;
import com.jujin.agent.quant.contract.TradingStrategy;
import com.jujin.agent.quant.backtest.trade.Order;
import com.jujin.agent.quant.backtest.trade.RiskManager;

/**
 * 测试辅助 — 走与 {@code ScoringSignalProvider.evaluate} 相同的生产路径:
 * {@code strategy.assess(ctx)} → {@code RiskManager.execute(intent, ctx, params)}。
 *
 * <p>保证策略测试验证的是真实执行链路（门控 → 意图 → 风控/槽位 → 订单），
 * 而不是只测策略内部的裸意图。
 */
final class StrategyTestSupport {

    private StrategyTestSupport() {}

    static List<Order> run(TradingStrategy strategy, DateContext ctx) {
        return run(strategy, ctx, new RiskManager(),
            StrategyParams.defaultsFor(strategy.definition().id()).trade());
    }

    static List<Order> run(TradingStrategy strategy, DateContext ctx, RiskManager riskManager) {
        return run(strategy, ctx, riskManager,
            StrategyParams.defaultsFor(strategy.definition().id()).trade());
    }

    /** 显式传入 TradeParams（覆盖默认 — 如测试自定义硬止损参数）。 */
    static List<Order> run(TradingStrategy strategy, DateContext ctx, RiskManager riskManager,
                           StrategyParams.TradeParams tp) {
        var intent = strategy.assess(ctx);
        return riskManager.execute(intent, ctx, tp);
    }

    /** 20 字段 StockScore 便捷构造（默认 bear/counter/consol = 50，roadmap = 10，aigu 四件套 = 0）。 */
    static StockScore score(String code, String name, double momentum, double garp) {
        return new StockScore(code, name, "", 50, 50, 50, 50, 50, momentum, garp,
            50, 50, 10, 50, 50, 50, 0, 0, 0, 0);
    }

    /** 20 字段 StockScore 便捷构造（value/fund/valuation 可指定）。 */
    static StockScore scoreValue(String code, String name, double value, double fund, double valuation) {
        return new StockScore(code, name, "", 50, fund, 50, 50, value, 50, 50, 50,
            valuation, 10, 50, 50, 50, 0, 0, 0, 0);
    }
}
