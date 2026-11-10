package com.jujin.agent.quant.strategy;

import com.jujin.agent.quant.backtest.*;
import com.jujin.agent.quant.contract.StrategyParams.TradeParams;
import com.jujin.agent.quant.contract.StrategyParams.TimingPolicy;
import com.jujin.agent.data.*;
import java.time.LocalDate;
import java.util.*;
import com.jujin.agent.quant.contract.EntryMode;
import com.jujin.agent.quant.contract.ExitReason;
import com.jujin.agent.quant.contract.DateContext;
import com.jujin.agent.quant.contract.Intent;
import com.jujin.agent.quant.contract.StockScore;
import com.jujin.agent.quant.contract.StrategyDef;
import com.jujin.agent.quant.contract.StrategyParams;
import com.jujin.agent.quant.contract.TradingStrategy;
import com.jujin.agent.data.Market;
import com.jujin.agent.data.SectorRSService;
import com.jujin.agent.data.TradingCalendar;

public final class ValueStrategy implements TradingStrategy {

    private final TradeParams tp;
    private final TimingPolicy timing;
    private final SectorRSService sectorRSService;
    private final boolean monitoringEnabled;

    private static final double VALUATION_FLOOR = 45;  // 放宽估值门槛: 55→45, 让"足够便宜"的股票入选
    private static final double OVERVALUATION_EXIT = 25;
    private static final int MAX_ADD_COUNT = 3;
    private static final double SECTOR_ACCEL_THRESHOLD = 45;
    private static final double[] DRAWDOWN_TIERS = {-0.10, -0.20, -0.30};
    private static final double[] DRAWDOWN_MULTIPLIERS = {2.0, 3.0, 5.0};

    // AIGU 择时门控（宽松版）
    private static final double CS_ENTRY_GATE = 15;    // 多头逆击≥15(放松: 价值股不该被技术反转卡死)
    private static final double BS_SKIP_GATE  = 60;    // 空头杀伤≥60→暂缓
    private static final double CZ_OVERWEIGHT = 15;    // 横盘≥15→重仓信号(放松)

    public ValueStrategy(TradeParams tradeParams, TimingPolicy timingPolicy, SectorRSService srs) {
        this.tp = tradeParams; this.timing = timingPolicy;
        this.sectorRSService = srs; this.monitoringEnabled = srs != null;
    }
    public ValueStrategy(TradeParams tradeParams, TimingPolicy timingPolicy) { this(tradeParams, timingPolicy, null); }
    public ValueStrategy() { this(StrategyParams.value().trade(), StrategyParams.value().timing(), null); }
    @Override public StrategyDef definition() { return StrategyDef.VALUE; }

    @Override
    public Intent assess(DateContext ctx) {
        var intent = new Intent();
        var scoreMap = new HashMap<String, StockScore>();
        for (var s : ctx.ranked()) scoreMap.put(s.code(), s);

        int targetCount = timing.targetCount(ctx.snapshot().timingScore(),
            ctx.snapshot().benchmarkDrawdown60d());
        intent.target(targetCount);

        // 择时空仓 → 全卖
        if (targetCount <= 0) {
            for (var p : ctx.holdings()) {
                intent.sell(p, ExitReason.MANUAL,
                    String.format("择时空仓 评分%.0f", ctx.snapshot().timingScore()));
            }
            return intent;
        }

        // ── 出场: 止盈 / 持仓到期 / 估值过高 / 基本面恶化 ──
        for (var p : ctx.holdings()) {
            if (p.returnPct() >= tp.takeProfit()) {
                intent.sell(p, ExitReason.TAKE_PROFIT,
                    String.format("止盈 +%.0f%%", p.returnPct() * 100));
                continue;
            }
            if (tp.maxHoldingDays() > 0 && tradingDays(p.entryDate(), ctx.date()) >= tp.maxHoldingDays()) {
                intent.sell(p, ExitReason.TIME_STOP,
                    "价值持仓到期 " + tradingDays(p.entryDate(), ctx.date()) + "天");
                continue;
            }
            var s = scoreMap.get(p.code());
            if (s == null) {
                // 持仓掉出评分池 = 未通过质量/规模闸门(净利连降、ROE转负、杠杆超标等)
                // 或流动性/ST 预过滤 — 均为基本面/可交易性恶化信号，死扛会放大亏损
                // （山西焦煤 2023-05 买入后 2024-05 被闸门剔除，s==null 曾导致出场
                //   检查全部跳过、扛到 TIME_STOP -38.6% 的教训）。
                intent.sell(p, ExitReason.SIGNAL_REVERSAL, "掉出价值池(闸门剔除)");
                continue;
            }
            if (s.valuationScore() < OVERVALUATION_EXIT) {
                intent.sell(p, ExitReason.SIGNAL_REVERSAL, "估值过高:" + Math.round(s.valuationScore()));
            } else if (s.fundamentalScore() < tp.scoreFloor()) {
                intent.sell(p, ExitReason.SIGNAL_REVERSAL, "基本面恶化:" + Math.round(s.fundamentalScore()));
            }
        }

        // ── 确认期补满: 首仓后 confirmDays 天, 未深跌(未触发三档加仓)且评分仍达标 → 补满 ──
        // 意义: 价值股买入后上涨/横盘 → 补满吃全收益(此前首仓后无补满机制,
        // 洛阳钼业+59%只吃到半仓); 深跌 → 由下方三档越跌越买接管(摊低成本)。
        for (var p : ctx.holdings()) {
            if (intent.sells.stream().anyMatch(sc -> sc.position().code().equals(p.code()))) continue;
            if (p.addCount() > 0) continue;  // 已三档加仓过(说明深跌过) → 不补满
            if (tp.confirmDays() <= 0) continue;
            if (tradingDays(p.entryDate(), ctx.date()) < tp.confirmDays()) continue;
            var s = scoreMap.get(p.code());
            if (s == null || s.valueScore() < tp.addScoreMin()) continue;  // 评分仍达加仓门槛65(补满=确认高质量, 低分股不翻倍下注)
            if (p.returnPct() < -0.05) continue;  // 浮亏超5% → 交给三档加仓(观察区不动作)
            intent.add(p, 1.0, String.format("确认期补满 %d天 现%.0f%%",
                tradingDays(p.entryDate(), ctx.date()), p.returnPct() * 100));
        }

        // ── 三档浮亏加仓（越跌越买）: 浮亏档位 × 底仓倍数 ──
        for (var p : ctx.holdings()) {
            if (intent.sells.stream().anyMatch(sc -> sc.position().code().equals(p.code()))) continue;
            if (p.addCount() >= MAX_ADD_COUNT) continue;  // 三档打完

            int tier = p.addCount();  // 0=第1档, 1=第2档, 2=第3档
            double trigger = DRAWDOWN_TIERS[tier];
            if (p.returnPct() > trigger) continue;

            var s = scoreMap.get(p.code());
            if (s == null || s.valueScore() < tp.addScoreMin()) continue;

            // 底仓投资额 × 档位倍数 → 目标加仓额 / 当前市值 = deltaRatio
            double monitoringInvestment = p.initialShares() * p.monitoringCost();
            double targetAdd = monitoringInvestment * DRAWDOWN_MULTIPLIERS[tier];
            double currentMV = p.marketValue();
            double deltaRatio = currentMV > 0 ? targetAdd / currentMV : 1.0;
            deltaRatio = Math.min(deltaRatio, 10.0);  // 上限保护: 单次不超过市值 10 倍

            intent.add(p, deltaRatio, String.format("三档加仓[%d/3] 浮亏%.0f%% 底仓%.0f股×%.1f倍 目标+%.0f",
                tier + 1, p.returnPct() * 100, p.initialShares(), DRAWDOWN_MULTIPLIERS[tier], targetAdd));
        }

        // ── 买入: 基本面达标 + AIGU 择时门控 ──
        for (var s : ctx.ranked()) {
            if (s.valueScore() < tp.entryValueMin()) continue;
            if (s.fundamentalScore() < tp.entryFundMin()) continue;
            if (s.valuationScore() < VALUATION_FLOOR) continue;

            // 🆕 AIGU 择时管线:
            //   COUNTER_STRIKE ≥ 60 → 多头已反击, 可以进场
            //   BEAR_STRIKE ≥ 70   → 空头发力中, 暂缓 (越跌PE越低, 但等等再买)
            //   CONSOL_ZONE ≥ 40   → 横盘整理充分, 重仓信号
            if (s.counterStrike() < CS_ENTRY_GATE && s.consolZone() < CZ_OVERWEIGHT) continue;
            if (s.bearStrike() > BS_SKIP_GATE) continue;

            // 建仓模式: SCALING 首仓(同批等分, 相对权重在单批内抵消) + 上方"确认期补满"翻倍;
            // 实盘 RS 加速度 < 45(板块弱) → QUARTER 底仓监测, ≥ 45 → SCALING 正常建仓
            EntryMode mode = EntryMode.SCALING;
            if (monitoringEnabled) {
                try {
                    double rsAccel = sectorRSService.getStockRSAccel(s.code(), ctx.date());
                    mode = rsAccel >= SECTOR_ACCEL_THRESHOLD ? EntryMode.SCALING : EntryMode.QUARTER;
                } catch (Exception ignored) {}
            }

            String tag = s.consolZone() >= CZ_OVERWEIGHT
                ? String.format("价值%.0f ☆横盘重仓", s.valueScore())
                : String.format("价值%.0f CS%.0f", s.valueScore(), s.counterStrike());
            intent.buy(s, tag, mode);
        }

        return intent;
    }

    private static int tradingDays(LocalDate from, LocalDate to) {
        int c = 0; var d = from;
        while (!d.isAfter(to)) { if (TradingCalendar.isTradingDay(d, Market.CN)) c++; d = d.plusDays(1); }
        return c;
    }
}
