package com.jujin.agent.quant.strategy;

import com.jujin.agent.quant.contract.Position;
import com.jujin.agent.quant.contract.StrategyParams;
import com.jujin.agent.quant.contract.StrategyParams.TradeParams;
import com.jujin.agent.quant.contract.StrategyParams.TimingPolicy;
import com.jujin.agent.data.Market;
import com.jujin.agent.data.TradingCalendar;
import com.jujin.agent.quant.contract.StockScore;
import com.jujin.agent.quant.contract.StrategyDef;

import java.time.LocalDate;
import java.util.*;
import com.jujin.agent.quant.contract.ExitReason;
import com.jujin.agent.quant.contract.DateContext;
import com.jujin.agent.quant.contract.Intent;
import com.jujin.agent.quant.contract.TradingStrategy;

/**
 * GARP 型策略 — 成长+估值+择时控仓。
 *
 * <p>参数由 {@link TradeParams} + {@link TimingPolicy}(NEUTRAL) 注入。
 *
 * <pre>
 * 持仓: TimingPolicy.targetCount (NEUTRAL: 保底仓1只, 永不空仓)
 * 周期: minHoldingDays - maxHoldingDays 天
 * 出场: 止盈 takeProfit / 持仓 &gt; maxHoldingDays 时间止损 / garpScore &lt; scoreFloor
 * 换股: 每 reviewInterval 天审视, 评分差 > replaceDelta 才换
 * 因子: garpScore >= entryGate
 * </pre>
 */
public final class GarpStrategy implements TradingStrategy {

    private final TradeParams tp;
    private final TimingPolicy timing;

    /** 全参数构造。 */
    public GarpStrategy(TradeParams tradeParams, TimingPolicy timingPolicy) {
        this.tp = tradeParams;
        this.timing = timingPolicy;
    }

    /** 无参构造(= 现状行为, 回归保护)。 */
    public GarpStrategy() {
        this(StrategyParams.garp().trade(), StrategyParams.garp().timing());
    }

    @Override
    public StrategyDef definition() { return StrategyDef.GARP; }

    @Override
    public Intent assess(DateContext ctx) {
        var intent = new Intent();
        var holdings = ctx.holdings();
        var snapshot = ctx.snapshot();
        var todayRanked = ctx.ranked();
        var heldCodes = holdingCodes(holdings);
        // 预构建评分 map，避免 findScore 线性扫描
        var scoreMap = new HashMap<String, StockScore>(todayRanked.size());
        for (var s : todayRanked) scoreMap.put(s.code(), s);

        int targetCount = timing.targetCount(snapshot.timingScore(), snapshot.benchmarkDrawdown60d());
        // 持仓上限取 holdCount 和 TimingPolicy 的较小值
        int maxHold = Math.min(tp.holdCount(), targetCount);
        intent.target(maxHold);

        // ══ 出场 ══
        if (targetCount == 1 && holdings.size() > 1) {
            holdings.stream()
                .sorted(Comparator.comparingDouble(p -> {
                    var s = scoreMap.get(p.code());
                    return s != null ? -s.garpScore() : 0.0;
                }))
                .skip(1)
                .forEach(pos -> intent.sell(pos, ExitReason.MANUAL,
                    String.format("择时降仓 评分%.0f", snapshot.timingScore())));
        }

        for (Position pos : holdings) {
            if (intent.sells.stream().anyMatch(sc -> sc.position().code().equals(pos.code())))
                continue;
            int tradeDays = countTradingDays(pos.entryDate(), ctx.date());
            var score = Optional.ofNullable(scoreMap.get(pos.code()));
            if (pos.returnPct() >= tp.takeProfit()) {
                intent.sell(pos, ExitReason.TAKE_PROFIT,
                    String.format("止盈 +%.0f%%", pos.returnPct() * 100));
                continue;
            }
            if (tradeDays >= tp.maxHoldingDays()) {
                intent.sell(pos, ExitReason.TIME_STOP,
                    "GARP持仓到期 " + tradeDays + "天");
                continue;
            }
            if (score.isPresent() && score.get().garpScore() < tp.scoreFloor()) {
                intent.sell(pos, ExitReason.SIGNAL_REVERSAL,
                    "GARP评分跌破 " + tp.scoreFloor());
                continue;
            }
            // 艾古路线图: 出货/混沌期 → 强制离场
            if (score.isPresent() && score.get().roadmapStage() < 10) {
                intent.sell(pos, ExitReason.SIGNAL_REVERSAL,
                    "路线图出货期 阶段" + Math.round(score.get().roadmapStage()));
                continue;
            }
            if (tradeDays >= tp.minHoldingDays() && tradeDays % tp.reviewInterval() == 0) {
                var better = findReplacement(pos, todayRanked, heldCodes, scoreMap);
                if (better.isPresent()) {
                    intent.sell(pos, ExitReason.RANK_DECLINE,
                        "月度升级: " + better.get().code());
                    intent.buy(better.get(), "GARP升级 " + Math.round(better.get().garpScore()));
                    heldCodes.remove(pos.code());
                    heldCodes.add(better.get().code());
                }
            }
        }

        var exited = new HashSet<String>();
        intent.sells.forEach(sc -> exited.add(sc.position().code()));

        // ══ 入场 ══ — 持仓上限 maxHold（RiskManager 槽位复用 intent.target）
        for (StockScore s : todayRanked) {
            if (heldCodes.contains(s.code()) || exited.contains(s.code())) continue;
            if (s.garpScore() < tp.entryGate()) break;
            double price = snapshot.price(s.code());
            if (price <= 0) continue;
            intent.buy(s, String.format("GARP%.0f", s.garpScore()));
            heldCodes.add(s.code());
        }

        return intent;
    }

    private Optional<StockScore> findReplacement(Position pos, List<StockScore> ranked,
                                                  Set<String> held, Map<String, StockScore> scoreMap) {
        var cur = scoreMap.get(pos.code());
        if (cur == null) return Optional.empty();
        double curScore = cur.garpScore();
        for (StockScore s : ranked) {
            if (held.contains(s.code())) continue;
            if (s.garpScore() - curScore > tp.replaceDelta()) return Optional.of(s);
        }
        return Optional.empty();
    }

    private static Set<String> holdingCodes(List<Position> holdings) {
        var s = new HashSet<String>();
        holdings.forEach(p -> s.add(p.code()));
        return s;
    }

    private static int countTradingDays(LocalDate from, LocalDate to) {
        int count = 0;
        LocalDate d = from;
        while (!d.isAfter(to)) {
            if (TradingCalendar.isTradingDay(d, Market.CN)) count++;
            d = d.plusDays(1);
        }
        return count;
    }
}
