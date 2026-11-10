package com.jujin.agent.quant.strategy;

import com.jujin.agent.quant.contract.Position;
import com.jujin.agent.quant.contract.StrategyParams;
import com.jujin.agent.quant.contract.StrategyParams.TradeParams;
import com.jujin.agent.quant.contract.StrategyParams.TimingPolicy;
import com.jujin.agent.data.Market;
import com.jujin.agent.data.TradingCalendar;
import com.jujin.agent.quant.factor.SectorHeatService;
import com.jujin.agent.quant.contract.StockScore;
import com.jujin.agent.quant.contract.StrategyDef;

import java.time.LocalDate;
import java.util.*;
import com.jujin.agent.quant.contract.EntryMode;
import com.jujin.agent.quant.contract.ExitReason;
import com.jujin.agent.quant.contract.DateContext;
import com.jujin.agent.quant.contract.Intent;
import com.jujin.agent.quant.contract.TradingStrategy;

/**
 * 动量型策略 — 趋势在哪就持有多久，没有固定持仓期限。
 *
 * <p>参数由 {@link TradeParams} + {@link TimingPolicy}(TREND_AWARE) 注入。
 *
 * <pre>
 * 入场: 动量分 ≥ entryGate(含板块热度补正) + Kelly 正期望门 → 按排名买入
 * 出场:
 *   1. 择时: targetCount==0 (弱趋势) → 全部持仓减半仓（不再清仓割肉）
 *   2. 信号反转: 动量分跌破 signalFloor
 *   3. 趋势衰减: 动量比入场时下降 >30
 *   4. 审视换股: 每 21 交易日清掉排名最差且亏损的最多 3 只
 *   5. 去弱留强: 每轮砍掉最弱的 weakCutCount 只（仅亏损仓）
 * 风控: 峰值回撤统一出场（亏损仓 peak≈0 等价绝对止损；先涨后跌按回撤提前认错）
 *       + 阶梯止盈由 RiskManager/PortfolioConstruction 统一执行
 * 仓位: TimingPolicy.targetCount (TREND_AWARE: 65→5, 50→3, 40→1, else→0)
 * </pre>
 */
public final class MomentumStrategy implements TradingStrategy {

    private final TradeParams tp;
    private final TimingPolicy timing;
    private final SectorHeatService sectorHeatService;   // nullable — 板块热度补正

    /** 入场时动量分 — 趋势衰减出场判断（每回测实例一份，会话隔离）。 */
    private final Map<String, Double> entryMomentum = new HashMap<>();

    /** 择时降险已减半的持仓（避免弱趋势持续期间每日重复减半，减到零仓）。 */
    private final Set<String> reducedCodes = new HashSet<>();

    /** 审视周期（交易日）: 满周期全量重排换股，周期内只做止损/加仓/去弱留强。 */
    private static final int REVIEW_INTERVAL_TRADING_DAYS = 21;

    /** 下跌趋势清仓后的重入保护: 冷却期(交易日) + 最低择时分 + 单日暴涨解除阈值。 */
    private static final int CLEAR_COOLDOWN_DAYS = 15;
    private static final double CLEAR_REENTER_TIMING = 40;
    private static final double CLEAR_SURGE_DAILY = 0.04;

    /** 下跌趋势清仓日（null = 未清仓）。 */
    private LocalDate clearDate;

    /** 审视日最多换股数（清掉排名最差且亏损的仓）。 */
    private static final int REVIEW_REPLACE_COUNT = 3;

    /** 上次全量审视日（null = 首次运行视为审视日）。 */
    private java.time.LocalDate lastReviewDate;

    public MomentumStrategy(TradeParams tradeParams, TimingPolicy timingPolicy) {
        this(tradeParams, timingPolicy, null);
    }

    public MomentumStrategy(TradeParams tradeParams, TimingPolicy timingPolicy,
                            SectorHeatService sectorHeatService) {
        this.tp = tradeParams; this.timing = timingPolicy; this.sectorHeatService = sectorHeatService;
    }

    public MomentumStrategy() { this(StrategyParams.momentum().trade(), StrategyParams.momentum().timing()); }

    @Override public StrategyDef definition() { return StrategyDef.MOMENTUM; }

    /** 距上次审视是否已满 21 个交易日。 */
    private boolean reviewDue(DateContext ctx) {
        if (lastReviewDate == null) return true;
        return tradingDays(lastReviewDate, ctx.date()) >= REVIEW_INTERVAL_TRADING_DAYS;
    }

    /** 入场门槛 — 横盘(CHOP)/市场过热/市场转弱/熊市(BEAR)时提高门槛, 避免追高-止损循环。
     *  <p>熊市门槛是 2024 年防御的核心: BEAR regime 占 2024 年 70% 交易日,
     *  且 BEAR 中反弹日 timingScore 仍可达 90+ (择时无法防御),
     *  只能在门槛层拦截新开仓。 */
    private double entryGate(DateContext ctx) {
        double gate = tp.entryGate();
        if (tp.chopGateBoost() > 0 && ctx.snapshot().trendRegime() == 1) {
            gate += tp.chopGateBoost();
        }
        if (tp.bearGateBoost() > 0 && ctx.snapshot().trendRegime() == 0) {
            gate += tp.bearGateBoost();
        }
        double chg20 = marketChg20(ctx);
        if (tp.overheatGateBoost() > 0 && chg20 > tp.overheatThreshold()) {
            gate += tp.overheatGateBoost();
        }
        if (tp.weakGateBoost() > 0 && chg20 < tp.weakThreshold()) {
            gate += tp.weakGateBoost();
        }
        return gate;
    }

    /** 基准指数近 20 日涨跌幅（数据不足返回 0）。 */
    private double marketChg20(DateContext ctx) {
        var mda = ctx.snapshot().fallback();
        if (mda == null) return 0;
        return mda.benchmarkChange20d(definition().benchmarkCode(), ctx.date());
    }

    @Override
    public Intent assess(DateContext ctx) {
        var intent = new Intent();
        var scoreMap = new HashMap<String, StockScore>();
        var rankMap = new HashMap<String, Integer>();
        for (int i = 0; i < ctx.ranked().size(); i++) {
            scoreMap.put(ctx.ranked().get(i).code(), ctx.ranked().get(i));
            rankMap.put(ctx.ranked().get(i).code(), i);
        }

        int targetCount = timing.targetCount(ctx.snapshot().timingScore(),
            ctx.snapshot().benchmarkDrawdown60d());
        intent.target(targetCount);

        // ── 下跌趋势规避（用户理念: 趋势动量必然规避下跌趋势）──
        // 清仓信号:
        //  1. 指数20日跌幅超阈值 → 无条件清仓(急跌规避)
        //  2. 市场宽度(中位个股20日涨幅)<阈值 且 均线长期弱势(MA20<MA200)
        //     → 清仓。MA200 条件区分: 真熊市(2023-05起/2024-01/04,
        //     MA20<MA200)清仓; 牛市回调(2025-01, MA20>MA200)宽度弱但
        //     不清仓(回调是启动机会, 2025-01 清仓错过 1-22 启动+2月大涨
        //     使 2025 切片 +113.5%→+18.8%)
        // 重入保护: 清仓后冷却期 + timing≥门槛, 避免 chg20 窗口滑出暴跌日
        // 自动转正导致的反抽点重入被套(W3 实证); 冷却期内指数单日暴涨
        // (政策底/反转日)可提前解除冷却, 捕捉 2024-09-24 式右侧反弹。
        double chg20 = marketChg20(ctx);
        double medianChg20 = ctx.snapshot().medianChg20();
        boolean widthWeak = tp.weakClearWidth() > 0 && medianChg20 < -tp.weakClearWidth();
        if (widthWeak && ctx.snapshot().fallback() != null) {
            widthWeak = ctx.snapshot().fallback().benchmarkMa20BelowMa200(
                definition().benchmarkCode(), ctx.date());
        }
        boolean weakMarket = (tp.weakClearThreshold() > 0 && chg20 < -tp.weakClearThreshold())
            || widthWeak;

        if (weakMarket) {
            clearDate = ctx.date();
            for (var p : ctx.holdings()) {
                if (intent.sells.stream().anyMatch(sc -> sc.position().code().equals(p.code()))) continue;
                intent.sell(p, ExitReason.MANUAL,
                    String.format("下跌趋势规避 指数20日%.1f%% 宽度%.1f%%",
                        chg20 * 100, medianChg20 * 100));
            }
            return intent;
        }
        // 清仓冷却: 冷却期内禁止买入(已清仓的退出记录保持空仓等待)
        if (clearDate != null) {
            boolean surge = ctx.snapshot().fallback() != null
                && ctx.snapshot().fallback().benchmarkChange1d(
                    definition().benchmarkCode(), ctx.date()) > CLEAR_SURGE_DAILY;
            if (!surge && tradingDays(clearDate, ctx.date()) < CLEAR_COOLDOWN_DAYS) {
                intent.target(0);
                return intent;
            }
            if (!surge && ctx.snapshot().timingScore() < CLEAR_REENTER_TIMING) {
                intent.target(0);
                return intent;
            }
            clearDate = null;  // 冷却/门槛通过 → 重入解除清仓状态
        }

        // ── 均线空头否决（结构性熊市识别, 用户理念: 整体弱则空仓）──
        // 基准指数 MA20<MA60 → 禁止新开仓(转弱即规避), 除非单日暴涨
        // (政策底/反转日)解除 — 2024-09-24 式右侧反弹必须参与。
        // 判定用 MA20<MA60(比 MA20<MA60<MA200 更敏感): 2023-04/07 弱震荡
        // 追高(-1.6%/-4.6%)、2026-06/07 高位崩盘反复重入(-19.9%)均发生在
        // MA20<MA60 但 MA20 可能仍在 MA200 上方的阶段; 2025-10 后分化市
        // MA20>MA60 不受影响(保留 +72pp 收益)。
        if (tp.maVeto() && ctx.snapshot().fallback() != null
                && ctx.snapshot().fallback().benchmarkMa20BelowMa60(
                    definition().benchmarkCode(), ctx.date())) {
            boolean surge = ctx.snapshot().fallback().benchmarkChange1d(
                definition().benchmarkCode(), ctx.date()) > CLEAR_SURGE_DAILY;
            if (!surge) {
                intent.target(0);
                return intent;
            }
        }

        // 弱趋势 → 全部持仓减半仓（不是清仓）— 日志实证: 旧版择时清仓 18 笔 -147.7% 割在底部,
        // 减半保留半仓: 趋势恢复可继续持有, 继续走坏由峰值回撤止损接管
        if (targetCount <= 0) {
            for (var p : ctx.holdings()) {
                if (intent.sells.stream().anyMatch(sc -> sc.position().code().equals(p.code()))) continue;
                if (reducedCodes.contains(p.code())) continue;  // 已减半不再重复减
                intent.add(p, -0.5,
                    String.format("择时降险 减半仓 择时分%.0f 现%.0f%%",
                        ctx.snapshot().timingScore(), p.returnPct() * 100));
                reducedCodes.add(p.code());
            }
            return intent;
        }

        // 去弱留强
        var mature = new ArrayList<Position>();
        for (var p : ctx.holdings()) {
            if (tradingDays(p.entryDate(), ctx.date()) >= Math.max(tp.minHoldingDays(), tp.confirmDays()))
                mature.add(p);
        }
        if (mature.size() > tp.holdCount() / 2) {
            mature.sort((a, b) -> {
                double sa = scoreMap.containsKey(a.code()) ? scoreMap.get(a.code()).momentumScore() : 0;
                double sb = scoreMap.containsKey(b.code()) ? scoreMap.get(b.code()).momentumScore() : 0;
                return Double.compare(sa, sb);
            });
            for (int i = 0; i < Math.min(tp.weakCutCount(), mature.size()); i++) {
                var p = mature.get(i);
                var s = scoreMap.get(p.code());
                // 只砍亏损仓 — 盈利仓即使分数回落也保留（让利润奔跑，由移动止盈/趋势衰减接管）
                if (s != null && p.returnPct() < 0 && s.momentumScore() < tp.signalFloor())
                    intent.sell(p, ExitReason.SIGNAL_REVERSAL,
                        String.format("去弱留强 %.0f", s.momentumScore()));
            }
        }

        // 出场信号 — 趋势走坏由 PortfolioConstruction 的峰值回撤止损统一执行（策略层不再用排名出场）:
        // 亏损仓/先涨后跌仓: 从峰值回撤 ≥ stopLoss → 走
        // 盈利仓: 从峰值回撤 ≥ trailDrawdown → 走（移动止盈）
        // 策略层只保留两个补充信号:
        //   1. 动量分跌破 signalFloor — 分数崩溃（不依赖价格回撤）
        //   2. 趋势衰减: 动量比入场时下降 >30 — 趋势结构破坏
        for (var p : ctx.holdings()) {
            if (intent.sells.stream().anyMatch(sc -> sc.position().code().equals(p.code()))) continue;
            // 持仓到期: 理念"持股1-4周"硬约束 — maxHoldingDays(20) 交易日强制了结,
            // 让"每周可换股"有兜底(趋势已死的长持仓不再占用槽位)
            if (tp.maxHoldingDays() > 0 && tradingDays(p.entryDate(), ctx.date()) >= tp.maxHoldingDays()) {
                intent.sell(p, ExitReason.TIME_STOP,
                    "持仓到期 " + tradingDays(p.entryDate(), ctx.date()) + "天");
                continue;
            }
            if (tp.minHoldingDays() > 0 && tradingDays(p.entryDate(), ctx.date()) < tp.minHoldingDays()) continue;
            var s = scoreMap.get(p.code());

            if (s != null && s.momentumScore() < tp.signalFloor()) {
                intent.sell(p, ExitReason.SIGNAL_REVERSAL,
                    String.format("动量反转 %.0f", s.momentumScore()));
            } else if (s != null) {
                // 趋势衰减: 动量比入场时下降 >30 → 趋势破了（旧版行为恢复）
                double entry = entryMomentum.getOrDefault(p.code(), 0.0);
                if (entry > 0 && entry - s.momentumScore() > 30) {
                    intent.sell(p, ExitReason.SIGNAL_REVERSAL,
                        String.format("趋势衰减 入场%.0f→当前%.0f", entry, s.momentumScore()));
                }
            }
        }

        // 审视日（满 21 交易日）: 全量重排 — 清掉排名最差且亏损的最多 REVIEW_REPLACE_COUNT 只，
        // 让出槽位给新热点（下方买入候选自动补入）。周期内不做整体换股，只靠止损/加仓/去弱留强。
        if (reviewDue(ctx)) {
            var weak = ctx.holdings().stream()
                .filter(p -> intent.sells.stream().noneMatch(sc -> sc.position().code().equals(p.code())))
                .filter(p -> p.returnPct() < 0)                                // 只清亏损仓
                .filter(p -> tradingDays(p.entryDate(), ctx.date()) >= tp.minHoldingDays())
                .sorted(Comparator.comparingInt(
                    (Position p) -> rankMap.getOrDefault(p.code(), Integer.MAX_VALUE)).reversed())
                .limit(REVIEW_REPLACE_COUNT)
                .toList();
            for (var p : weak) {
                int rank = rankMap.getOrDefault(p.code(), Integer.MAX_VALUE);
                intent.sell(p, ExitReason.RANK_DECLINE,
                    String.format("审视换股 排名%d 现%.0f%%", rank, p.returnPct() * 100));
            }
            lastReviewDate = ctx.date();
        }

        // 清理已卖出股票的入场动量记录 + 择时降险标记
        intent.sells.forEach(sc -> { entryMomentum.remove(sc.position().code()); reducedCodes.remove(sc.position().code()); });

        // 确认期满仓: 首仓 SCALING 一半, 确认期后动量分仍 ≥ 入场门槛 → 补满
        for (var p : ctx.holdings()) {
            if (intent.sells.stream().anyMatch(sc -> sc.position().code().equals(p.code()))) continue;
            if (p.addCount() > 0) continue;
            if (tp.confirmDays() <= 0 || tradingDays(p.entryDate(), ctx.date()) < tp.confirmDays()) continue;
            var s = scoreMap.get(p.code());
            if (s == null || s.momentumScore() < entryGate(ctx)) continue;
            intent.add(p, 1.0, String.format("确认期满仓 %d天",
                tradingDays(p.entryDate(), ctx.date())));
        }

        // 买入候选（排名顺序 + 门控；SCALING 首仓）
        // C: 候选池 ×3→×5 — 2025 诊断: 药明康德 2025-02 动量分 70(过门槛) 但 top15
        // 被 75-83 分小盘妖股霸榜, 刚启动的中盘龙头排不进; 扩大候选池让其可入选
        // D: 排除北交所(920/8/4 开头) — 榜单被北交所微盘妖股霸占(75-83分), 其涨幅
        // 波动极端(流动性风险), 排除后沪/深中盘龙头可进入候选
        var buys = new ArrayList<StockScore>();
        for (var s : ctx.ranked()) {
            if (s.momentumScore() < entryGate(ctx)) break;  // 排名有序，首个破门槛即停
            if (kellyOf(s.momentumScore()) < tp.kellyFilter()) continue;  // 凯利正期望门
            String c = s.code();
            if (c.startsWith("92") || c.startsWith("8") || c.startsWith("4")) continue;  // 排除北交所
            // 入场降追高: 近 5 日涨幅已超 chaseFilter → 暂缓买入等回踩
            // (2022-2024 熊市段止损单 29 笔 -196k 中多数持仓 3-14 天即 -10%以上,
            //  滨海能源 3 天 -20%/万林物流 3 天 -23% 均为暴涨后追入形态)
            if (tp.chaseFilter() > 0 && shortTermRally(c, ctx) > tp.chaseFilter()) continue;
            buys.add(s);
            if (buys.size() >= targetCount * 5) break;
        }
        // 板块热度补正 → 按补正后得分重排（只对通过门槛的候选）
        buys.sort(Comparator.comparingDouble(s -> -effectiveScore(s, ctx)));
        for (var s : buys) {
            double eff = effectiveScore(s, ctx);
            intent.buy(s, String.format("动量%.0f%s", eff,
                eff > s.momentumScore() + 0.5 ? " ↑板块" : ""), EntryMode.SCALING);
            entryMomentum.put(s.code(), s.momentumScore());  // 记录入场动量用于趋势衰减
        }

        return intent;
    }

    // ── 门控工具 ─────────────────────────────────────

    /** 个股近 5 交易日涨幅（数据不足返回 0 — 无 K 线时不拦截）。 */
    private double shortTermRally(String code, DateContext ctx) {
        var mda = ctx.snapshot().fallback();
        if (mda == null) return 0;
        var bars = mda.historyBars(code, ctx.snapshot().market(),
            ctx.date().minusDays(10), ctx.date());
        if (bars.size() < 2) return 0;
        var last = bars.get(bars.size() - 1);
        int lookback = Math.min(5, bars.size() - 1);
        var base = bars.get(bars.size() - 1 - lookback);
        double baseClose = base.close().doubleValue();
        if (baseClose <= 0) return 0;
        return last.close().doubleValue() / baseClose - 1;
    }

    /**
     * 分数段 Kelly 近似表 — 校准表（KellyCalibrationService）已删除后的替代实现：
     * 动量分越高 → 期望越正 → Kelly 值越大。kellyFilter(0.05) ≈ 动量分 ≥ 65 才进。
     */
    static double kellyOf(double momentumScore) {
        if (momentumScore >= 85) return 0.25;
        if (momentumScore >= 75) return 0.15;
        if (momentumScore >= 65) return 0.08;
        if (momentumScore >= 55) return 0.03;
        return 0.0;
    }

    /**
     * 板块热度补正: 候选股主概念板块热度 vs 全市场平均热度 → 补正 [sectorBoostMin, sectorBoostMax]。
     * 无板块服务或该股无概念标签时补正为 0。
     */
    private double sectorBoostOf(String code, DateContext ctx) {
        if (sectorHeatService == null) return 0;
        var heat = ctx.snapshot().sectorHeat();
        if (heat == null || heat.isEmpty()) return 0;
        try {
            var tags = sectorHeatService.getConceptTags(code);
            if (tags == null || tags.isEmpty()) return 0;
            Double h = heat.get(tags.get(0));
            if (h == null) return 0;
            double mean = heat.values().stream().mapToDouble(Double::doubleValue).average().orElse(h);
            return Math.max(tp.sectorBoostMin(), Math.min(tp.sectorBoostMax(), h - mean));
        } catch (Exception e) {
            return 0; // 板块服务异常不阻断选股
        }
    }

    /** 有效得分 = 动量分 + 板块热度补正。 */
    private double effectiveScore(StockScore s, DateContext ctx) {
        return s.momentumScore() + sectorBoostOf(s.code(), ctx);
    }

    private static int tradingDays(LocalDate from, LocalDate to) {
        int c = 0; var d = from;
        while (!d.isAfter(to)) { if (TradingCalendar.isTradingDay(d, Market.CN)) c++; d = d.plusDays(1); }
        return c;
    }
}
