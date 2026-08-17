package com.jujin.agent.quant.backtest.trade;

import com.jujin.agent.quant.backtest.StrategyParams;
import com.jujin.agent.quant.backtest.StrategyParams.TradeParams;
import com.jujin.agent.quant.backtest.StrategyParams.TimingPolicy;
import com.jujin.agent.data.Market;
import com.jujin.agent.data.TradingCalendar;
import com.jujin.agent.quant.StockScore;
import com.jujin.agent.quant.StrategyDef;

import java.time.LocalDate;
import java.util.*;

public final class AiguStrategy implements TradingStrategy {

    private final TradeParams tp;
    private final TimingPolicy timing;

    public AiguStrategy(TradeParams tradeParams, TimingPolicy timingPolicy) {
        this.tp = tradeParams; this.timing = timingPolicy;
    }
    public AiguStrategy() { this(StrategyParams.aigu().trade(), StrategyParams.aigu().timing()); }

    @Override public StrategyDef definition() { return StrategyDef.AIGU; }

    @Override
    public Intent assess(DateContext ctx) {
        var intent = new Intent();
        var scoreMap = new HashMap<String, StockScore>();
        for (var s : ctx.ranked()) scoreMap.put(s.code(), s);

        int targetCount = timing.targetCount(ctx.snapshot().timingScore(),
            ctx.snapshot().benchmarkDrawdown60d());
        if (targetCount < 2) targetCount = 2;
        intent.target(targetCount);

        boolean inBearZone = ctx.snapshot().benchmarkDrawdown60d() > 0.15
            || ctx.snapshot().timingScore() < 35;
        // 快速下跌区: 恢复到2只，给更多试错机会
        if (inBearZone) targetCount = 2;
        double gate = inBearZone ? Math.min(tp.entryGate(), 30) : tp.entryGate();

        // ── 策略特有卖出信号 ──
        for (var pos : ctx.holdings()) {
            int days = tradingDays(pos.entryDate(), ctx.date());
            var score = scoreMap.get(pos.code());

            if (score != null && score.roadmapStage() < 10) {
                intent.sell(pos, ExitReason.SIGNAL_REVERSAL,
                    "路线图出货 阶段" + Math.round(score.roadmapStage()));
                continue;
            }
            if (score != null && days >= tp.minHolding()
                && score.aiguScore() < tp.scoreFloor()) {
                intent.sell(pos, ExitReason.SIGNAL_REVERSAL,
                    String.format("AIGU反转 %.0f", score.aiguScore()));
                continue;
            }
            // 时间止损
            if (days >= tp.maxHolding()) {
                intent.sell(pos, ExitReason.TIME_STOP, "持仓到期 " + days + "天");
                continue;
            }
            // 换股审视
            if (days >= tp.minHolding() && days % tp.reviewInterval() == 0) {
                var better = findBetter(pos, ctx.ranked(), scoreMap, gate);
                if (better != null) {
                    intent.sell(pos, ExitReason.RANK_DECLINE, "升级:" + better.code());
                    intent.buy(better, "艾古升级 " + Math.round(better.aiguScore()));
                }
            }
        }

        // ── 买入候选（从排名选前 N; 分数门槛 — 历史缺陷：无门槛导致熊市满仓垃圾股）──
        var held = new HashSet<String>();
        ctx.holdings().forEach(p -> held.add(p.code()));
        for (var s : ctx.ranked()) {
            if (intent.buys.size() >= targetCount * 2) break;
            if (held.contains(s.code())) continue;
            if (s.aiguScore() < gate) break;  // 排名有序，首个破门槛即停（与 findBetter 同口径）
            String c = s.code();
            if (c.startsWith("92") || c.startsWith("8") || c.startsWith("4")) continue;  // 排除北交所(与momentum口径一致)
            intent.buy(s, String.format("艾古%.0f 阶段%.0f", s.aiguScore(), s.roadmapStage()));
        }

        return intent;
    }

    private StockScore findBetter(com.jujin.agent.quant.backtest.Position pos, List<StockScore> ranked,
                                   Map<String, StockScore> scoreMap, double gate) {
        var cur = scoreMap.get(pos.code());
        if (cur == null) return null;
        for (var s : ranked) {
            if (s.aiguScore() - cur.aiguScore() > tp.replaceDelta()
                && s.roadmapStage() >= 25 && s.aiguScore() >= gate)
                return s;
        }
        return null;
    }

    private static int tradingDays(LocalDate from, LocalDate to) {
        int c = 0; var d = from;
        while (!d.isAfter(to)) { if (TradingCalendar.isTradingDay(d, Market.CN)) c++; d = d.plusDays(1); }
        return c;
    }
}
