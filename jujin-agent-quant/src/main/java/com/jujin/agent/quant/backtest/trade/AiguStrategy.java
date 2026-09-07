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

    /**
     * 空头逆击即时退出阈值。
     *
     * <p>理论依据："越是明确的买点，次日放量不涨，越应该及时考虑回避风险。"
     * 有效信号 = 强势前期(≤30分) + 放量长阴/滞涨(30-50分) + 高位加成(≤20分)，
     * 决定性命中通常 ≥60。评分快照最长滞后 scoreRefreshInterval 个交易日，
     * 但这是当前唯一不依赖综合分自然衰减的逆击退出通道——原实现中 BEAR_STRIKE
     * 仅作选股负向权重，信号传导到卖出需等 aiguScore 跌破 scoreFloor，滞后数周。
     */
    private static final double BEAR_EXIT = 60;

    // ═══ 实验记录（2026-08-25, 全周期 2022-10~2026-08）═══
    // 基线: -9.29% / sharpe-0.22 / 8笔 / 均持437天
    // ① bearStrike≥60 即时退出: +9.25% / sharpe+0.10 / 29笔 / 均持202天 ← 保留
    // ② 叠加 counterStrike≥40 入场门控: -44.22% ← 已回滚。
    //    根因: 评分快照最长滞后10个交易日，稀疏事件作硬门控=突破后追认+
    //    长期无确认则踏空，入场时点系统性劣化。逆击确认需当日级信号源，
    //    快照门控不可行。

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
        // 艾古退出完全由策略信号驱动：路线图出货阶段 / AIGU 反转 / 换股审视。
        // 不设时间止损 — 固定 200 天窗口与"跟着路线图走"哲学冲突，
        // 熊市横盘仓被 TIME_STOP 杀在低位（2023-08 陕西煤业 -20.7%/安克创新 -39.4% 实证）。
        for (var pos : ctx.holdings()) {
            int days = tradingDays(pos.entryDate(), ctx.date());
            var score = scoreMap.get(pos.code());

            // ── 即时退出: 空头逆击命中（优先级最高，不等评分刷新）──
            if (score != null && score.bearStrike() >= BEAR_EXIT) {
                intent.sell(pos, ExitReason.SIGNAL_REVERSAL,
                    String.format("空头逆击 %.0f", score.bearStrike()));
                continue;
            }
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
            // 换股审视（days>0：建仓当日不审，首日评分即自身，无意义且 replaceDelta
            // 若未来调低会误触发首日换手）
            if (days > 0 && days >= tp.minHolding() && days % tp.reviewInterval() == 0) {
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
