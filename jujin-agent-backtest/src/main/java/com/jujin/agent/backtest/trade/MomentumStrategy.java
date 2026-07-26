package com.jujin.agent.backtest.trade;

import com.jujin.agent.backtest.MarketSnapshot;
import com.jujin.agent.backtest.Position;
import com.jujin.agent.backtest.StrategyParams;
import com.jujin.agent.backtest.StrategyParams.TradeParams;
import com.jujin.agent.backtest.StrategyParams.TimingPolicy;
import com.jujin.agent.strategy.StockScore;
import com.jujin.agent.strategy.StrategyDef;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.LocalDate;
import java.util.*;

/**
 * 动量型策略 — 趋势在哪就持有多久，没有固定持仓期限。
 *
 * <p>参数由 {@link TradeParams} + {@link TimingPolicy} 注入，
 * 默认值=现状 hardcode，回归保护。
 *
 * <pre>
 * 入场: 动量分 > entryGate → 按排名买入
 * 出场:
 *   1. 止损: 从买入价跌超 stopLoss
 *   2. 止盈: 收益超 takeProfit (保护利润)
 *   3. 信号反转: 动量分跌破 signalFloor (趋势彻底破了)
 *   4. 排名坠落: 跌出排名前 rankFloor
 *   5. 择时空仓: 指数择时 = floor
 *
 * 仓位: TimingPolicy.targetCount (DIRECTIONAL)
 * </pre>
 */
public final class MomentumStrategy implements TradingStrategy {

    private static final Logger LOG = LoggerFactory.getLogger("com.jujin.agent.backtest");

    private final TradeParams tp;
    private final TimingPolicy timing;

    /** 记录入场时的动量分, 用于趋势衰减出场判断。 */
    private final Map<String, Double> entryMomentum = new java.util.concurrent.ConcurrentHashMap<>();

    /** 全参数构造（新代码推荐）。 */
    public MomentumStrategy(TradeParams tradeParams, TimingPolicy timingPolicy) {
        this.tp = tradeParams;
        this.timing = timingPolicy;
    }

    /** 无参构造(= 现状行为, 回归保护)。 */
    public MomentumStrategy() {
        this(StrategyParams.momentum().trade(), StrategyParams.momentum().timing());
    }

    @Override
    public StrategyDef definition() { return StrategyDef.MOMENTUM; }

    @Override
    public List<Order> evaluate(LocalDate date, MarketSnapshot snapshot,
                                 List<Position> holdings, double availableCash,
                                 List<StockScore> todayRanked) {
        var orders = new ArrayList<Order>();
        var heldCodes = holdingCodes(holdings);
        // 预构建评分 map，避免 findScore 线性扫描
        var scoreMap = new java.util.HashMap<String, StockScore>(todayRanked.size());
        for (int ri = 0; ri < todayRanked.size(); ri++) scoreMap.put(todayRanked.get(ri).code(), todayRanked.get(ri));
        var rankMap = new java.util.HashMap<String, Integer>(todayRanked.size());
        for (int ri = 0; ri < todayRanked.size(); ri++) rankMap.put(todayRanked.get(ri).code(), ri);

        // 择时仓位: TimingPolicy 四档灰度 (trendAware: 65→5, 50→3, 40→1, else→0)
        int targetCount = timing.targetCount(snapshot.timingScore(), snapshot.benchmarkDrawdown60d());

        // ══ 出场 ══
        if (targetCount == 0) {
            for (Position pos : holdings) {
                orders.add(new Order.Exit(pos.code(), ExitReason.MANUAL,
                    String.format("熊市空仓")));
            }
        } else {
            // 0. 确认期满仓: 首仓买了一半,确认期过后补满
            for (Position pos : holdings) {
                if (tp.confirmDays() > 0 && countTradingDays(pos.entryDate(), date) >= tp.confirmDays()
                        && pos.addCount() == 0) {
                    var score = Optional.ofNullable(scoreMap.get(pos.code()));
                    if (score.isPresent() && score.get().momentumScore() >= tp.entryGate()) {
                        orders.add(new Order.Adjust(pos.code(), AdjustType.ADD, 1.0,
                            String.format("确认期满仓 %d天", countTradingDays(pos.entryDate(), date))));
                    }
                }
            }

            // 去弱留强: 仅针对已过确认期的持仓,砍掉动量分最低的
            if (tp.weakCutCount() > 0) {
                var matureHoldings = new ArrayList<Position>();
                for (Position pos : holdings) {
                    if (exitedCodes(orders).contains(pos.code())) continue;
                    if (tp.minHolding() > 0 && countTradingDays(pos.entryDate(), date) < tp.minHolding()) continue;
                    if (tp.confirmDays() > 0 && countTradingDays(pos.entryDate(), date) < tp.confirmDays()) continue;
                    matureHoldings.add(pos);
                }
                if (matureHoldings.size() > tp.holdCount() / 2) {
                    matureHoldings.sort((a, b) -> {
                        double sa = Optional.ofNullable(scoreMap.get(a.code())).map(s -> s.momentumScore()).orElse(0.0);
                        double sb = Optional.ofNullable(scoreMap.get(b.code())).map(s -> s.momentumScore()).orElse(0.0);
                        return Double.compare(sa, sb);
                    });
                    int cut = Math.min(tp.weakCutCount(), matureHoldings.size());
                    for (int i = 0; i < cut && i < matureHoldings.size(); i++) {
                        var pos = matureHoldings.get(i);
                        var s = Optional.ofNullable(scoreMap.get(pos.code()));
                        if (s.isPresent() && s.get().momentumScore() < tp.signalFloor()) {
                            orders.add(new Order.Exit(pos.code(), ExitReason.SIGNAL_REVERSAL,
                                String.format("去弱留强 %.0f", s.get().momentumScore())));
                        }
                    }
                }
            }

            for (Position pos : holdings) {
                if (exitedCodes(orders).contains(pos.code())) continue;
                if (tp.minHolding() > 0 && countTradingDays(pos.entryDate(), date) < tp.minHolding()) continue;
                double ret = pos.returnPct();
                int rank = rankMap.getOrDefault(pos.code(), Integer.MAX_VALUE);
                var score = Optional.ofNullable(scoreMap.get(pos.code()));

                // 1. 硬止损
                if (ret <= -tp.stopLoss()) {
                    orders.add(new Order.Exit(pos.code(), ExitReason.STOP_LOSS,
                        String.format("止损 %.0f%%", ret * 100)));
                }
                // 2. 止盈
                else if (ret >= tp.takeProfit()) {
                    orders.add(new Order.Exit(pos.code(), ExitReason.TAKE_PROFIT,
                        String.format("止盈 +%.0f%%", ret * 100)));
                }
                // 3. 信号反转：动量分跌破 signalFloor
                else if (score.isPresent() && score.get().momentumScore() < tp.signalFloor()) {
                    orders.add(new Order.Exit(pos.code(), ExitReason.SIGNAL_REVERSAL,
                        String.format("动量信号反转 %.0f", score.get().momentumScore())));
                }
                // 4. 排名坠落
                else if (rank > tp.rankFloor()) {
                    orders.add(new Order.Exit(pos.code(), ExitReason.RANK_DECLINE,
                        "排名坠落 " + rank));
                }
                // 5. 趋势衰减: 动量比入场时下降>30 → 趋势破了
                else if (score.isPresent()) {
                    double entry = entryMomentum.getOrDefault(pos.code(), 0.0);
                    if (entry > 0 && entry - score.get().momentumScore() > 30) {
                        orders.add(new Order.Exit(pos.code(), ExitReason.SIGNAL_REVERSAL,
                            String.format("趋势衰减 入场%.0f→当前%.0f", entry, score.get().momentumScore())));
                    }
                }
            }
        }

        var exited = new HashSet<String>();
        orders.stream().filter(o -> o instanceof Order.Exit)
            .forEach(o -> exited.add(((Order.Exit) o).code()));

        // 清理已卖出股票的入场动量记录
        exited.forEach(code -> entryMomentum.remove(code));

        // ══ 入场 ══ (首仓50%, confirmDays后补满)
        int activeHoldings = holdings.size() - exited.size();
        int slots = targetCount - activeHoldings;
        for (StockScore s : todayRanked) {
            if (slots <= 0) break;
            if (heldCodes.contains(s.code()) || exited.contains(s.code())) continue;
            if (s.momentumScore() >= tp.entryGate()) {
                double price = snapshot.price(s.code());
                if (price <= 0) continue;
                // 首仓只买目标的一半,等confirmDays后确认
                orders.add(new Order.Enter(s.code(), s.name(), EntryMode.SCALING, 0, price,
                    String.format("动量%.0f", s.momentumScore())));
                entryMomentum.put(s.code(), s.momentumScore());  // 记录入场动量用于趋势衰减
                heldCodes.add(s.code());
                slots--;
            }
        }

        return orders;
    }

    // ═══════════════════════════════════════════════════════════════
    // 辅助
    // ═══════════════════════════════════════════════════════════════



    private static Set<String> exitedCodes(List<Order> orders) {
        var s = new HashSet<String>();
        for (Order o : orders) if (o instanceof Order.Exit x) s.add(x.code());
        return s;
    }

    private static Set<String> holdingCodes(List<Position> holdings) {
        var s = new HashSet<String>();
        holdings.forEach(p -> s.add(p.code()));
        return s;
    }

    private static int countTradingDays(java.time.LocalDate from, java.time.LocalDate to) {
        int count = 0;
        var d = from;
        while (!d.isAfter(to)) {
            if (com.jujin.agent.data.TradingCalendar.isTradingDay(d, com.jujin.agent.data.Market.CN)) count++;
            d = d.plusDays(1);
        }
        return count;
    }
}
