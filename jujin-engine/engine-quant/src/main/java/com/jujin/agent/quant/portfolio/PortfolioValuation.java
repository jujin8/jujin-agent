package com.jujin.agent.quant.portfolio;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;

/**
 * 组合的**现价**估值 —— 持仓 + 行情 → 市值/浮盈亏/权重。
 *
 * <p>为什么不能直接用 {@link PortfolioState#totalValue()}：那是**成本价**口径，
 * 用来算权重得到的是“买入时的权重”，不是“现在的权重”（一只翻倍的票权重早已翻倍）。
 * 组合类工具统一走这里，避免 `list_holdings` / `portfolio_risk` / `holding_review`
 * 各算一遍、口径漂移。
 *
 * <p><b>取不到行情</b>时回退成本价，并把该持仓标记为 {@code estimated}；
 * 调用方决定是否在输出里提示。价格缺失且成本价也缺失时按 0 计。
 */
public final class PortfolioValuation {

    /** 单只持仓的现价估值。 */
    public record Position(String code, String name, int shares,
                           BigDecimal costBasis, BigDecimal price,
                           BigDecimal marketValue, BigDecimal pnl,
                           double weight, boolean estimated) {}

    /** 组合整体估值；{@code totalValue = cash + holdingsValue}。 */
    public record Valuation(BigDecimal cash, List<Position> positions,
                            BigDecimal holdingsValue, BigDecimal totalValue) {

        /** 行情缺失、按成本价估算的代码（保持持仓顺序）。 */
        public List<String> estimatedCodes() {
            return positions.stream().filter(Position::estimated).map(Position::code).toList();
        }
    }

    private PortfolioValuation() {}

    /**
     * @param holdings 持仓 lot；同一代码多行按行分别估值（调用方决定是否合并展示）
     * @param prices   现价查询；返回 null 或非正值表示取不到
     * @param cash     可用现金（可为负：诊断驱动的满仓买入可能被费用小幅透支）
     */
    public static Valuation value(List<Holding> holdings, Function<String, BigDecimal> prices,
                                  BigDecimal cash) {
        var lots = holdings == null ? List.<Holding>of() : holdings;
        var cashValue = cash == null ? BigDecimal.ZERO : cash;
        var priced = new ArrayList<PricedLot>(lots.size());
        BigDecimal holdingsValue = BigDecimal.ZERO;

        for (var holding : lots) {
            BigDecimal quoted = prices == null ? null : prices.apply(holding.code());
            boolean estimated = quoted == null || quoted.signum() <= 0;
            BigDecimal price = estimated
                ? (holding.costBasis() == null ? BigDecimal.ZERO : holding.costBasis())
                : quoted;
            BigDecimal shares = BigDecimal.valueOf(holding.shares());
            BigDecimal marketValue = price.multiply(shares);
            BigDecimal pnl = holding.costBasis() == null ? BigDecimal.ZERO
                : price.subtract(holding.costBasis()).multiply(shares);
            holdingsValue = holdingsValue.add(marketValue);
            priced.add(new PricedLot(holding, price, marketValue, pnl, estimated));
        }

        BigDecimal totalValue = cashValue.add(holdingsValue);
        double total = totalValue.doubleValue();
        var positions = new ArrayList<Position>(priced.size());
        for (var lot : priced) {
            double weight = total > 0 ? lot.marketValue().doubleValue() / total : 0;
            positions.add(new Position(lot.holding().code(), lot.holding().name(),
                lot.holding().shares(), lot.holding().costBasis(), lot.price(),
                lot.marketValue(), lot.pnl(), weight, lot.estimated()));
        }
        return new Valuation(cashValue, List.copyOf(positions),
            holdingsValue, totalValue);
    }

    private record PricedLot(Holding holding, BigDecimal price, BigDecimal marketValue,
                             BigDecimal pnl, boolean estimated) {}
}
