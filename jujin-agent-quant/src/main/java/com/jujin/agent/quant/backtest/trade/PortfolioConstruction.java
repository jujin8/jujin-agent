package com.jujin.agent.quant.backtest.trade;

import com.jujin.agent.quant.contract.StrategyParams.TradeParams;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import com.jujin.agent.quant.contract.DateContext;
import com.jujin.agent.quant.contract.Intent;
import com.jujin.agent.quant.contract.ExitReason;

/**
 * 组合构建器 — 意图 + 风控状态 + 槽位 → 组合目标列表（LEAN PortfolioConstruction 语义）。
 *
 * <p>职责：硬止损 / 移动止盈 / 阶梯止盈 / 策略卖出 / 策略加仓 / 槽位计算 / 买入意图落位。
 * 不含任何订单构造 — 目标只表达"对某标的做什么"，价格与手数由执行层处理。
 *
 * <p>状态（峰值收益、阶梯级别）由外部传入 {@link RiskManager.RiskState}，按回测会话隔离。
 */
public final class PortfolioConstruction {

    /**
     * 构建组合目标。
     * <p>流程: 硬止损 → 移动止盈 → 阶梯止盈 → 策略卖出 → 策略加仓 → 槽位 → 策略买入
     */
    public List<PortfolioTarget> build(Intent intent, DateContext ctx,
                                       TradeParams tp, RiskManager.RiskState state) {
        var targets = new ArrayList<PortfolioTarget>();
        var exited = new HashSet<String>();
        var held = new HashSet<String>();
        for (var p : ctx.holdings()) held.add(p.code());

        // ── 更新峰值 ──
        // 峰值收益下限 0：merge(Math::max) 会把首见即亏损的负值存为"峰值"，
        // 导致亏损仓 (peak-cur)=0 永远不触发止损 — 违背"亏损仓峰值≈0 → 等价绝对止损"的设计。
        for (var p : ctx.holdings()) {
            state.updatePeak(p.code(), Math.max(0, p.returnPct()));
        }

        // 策略已决定卖出的股票 — 止盈/阶梯止盈让位（同日不双单）
        var strategySellCodes = new HashSet<String>();
        for (var sc : intent.sells) strategySellCodes.add(sc.position().code());

        // ── 0. 峰值回撤止损（统一出场机制）: 从持仓峰值回撤 ≥ stopLoss → 全出。
        //    与移动止盈同构（亏损仓峰值≈0 → 等价于绝对止损；先涨后跌仓按峰值回撤提前认错）。
        //    趋势走坏用"回撤"而非"排名/绝对亏损"判断 — 2026-08 日志实证:
        //    排名坠落出场 21 笔 -126.4% 平均扛到 -6%, 峰值回撤可提前到 -10% 内截断。
        if (tp.enableHardStop()) {
            // 熊市条件止损: BEAR regime 用收紧阈值(崩盘日提前截断), 其他维持常规
            // (2024-04 微盘崩盘实证: 0.08 在熊市截断止损, 0.10 在牛市不被频繁震出)
            double stopLoss = (tp.bearStopLoss() > 0 && ctx.snapshot().trendRegime() == 0)
                ? tp.bearStopLoss() : tp.stopLoss();
            for (var p : ctx.holdings()) {
                double peak = state.peakOf(p.code());
                double cur = p.returnPct();
                if ((peak - cur) >= stopLoss) {
                    targets.add(PortfolioTarget.exit(p.code(), p.name(), ExitReason.STOP_LOSS,
                        String.format("峰值回撤止损 峰值%.0f%%→当前%.0f%%", peak * 100, cur * 100)));
                    exited.add(p.code());
                    state.reset(p.code());
                }
            }
        }

        // ── 1. 移动止盈: 峰值收益 ≥ 触发线 且 从峰值回撤 ≥ 回撤线 → 全出 ──
        for (var p : ctx.holdings()) {
            if (exited.contains(p.code()) || strategySellCodes.contains(p.code())) continue;
            double peak = state.peakOf(p.code());
            double cur = p.returnPct();
            if (peak >= tp.trailTrigger() && (peak - cur) >= tp.trailDrawdown()) {
                targets.add(PortfolioTarget.exit(p.code(), p.name(), ExitReason.TAKE_PROFIT,
                    String.format("移动止盈 峰值%.0f%%→当前%.0f%%", peak * 100, cur * 100)));
                exited.add(p.code());
                state.reset(p.code());
            }
        }

        // ── 2. 阶梯止盈 ──
        for (var p : ctx.holdings()) {
            if (exited.contains(p.code()) || strategySellCodes.contains(p.code())) continue;
            double gain = p.returnPct();
            int level = state.levelOf(p.code());
            if (ctx.snapshot().price(p.code()) <= 0) continue;

            if (gain >= tp.tier2Gain() && level < 2) {
                targets.add(PortfolioTarget.adjust(p.code(), p.name(), PortfolioTarget.TargetAction.REDUCE,
                    tp.tier2Pct(),
                    String.format("阶梯止盈%.0f%%卖%.0f%%仓 +%.0f%%", tp.tier2Gain()*100, tp.tier2Pct()*100, gain*100)));
                state.setLevel(p.code(), 2);
            } else if (gain >= tp.tier1Gain() && level < 1) {
                targets.add(PortfolioTarget.adjust(p.code(), p.name(), PortfolioTarget.TargetAction.REDUCE,
                    tp.tier1Pct(),
                    String.format("阶梯止盈%.0f%%卖%.0f%%仓 +%.0f%%", tp.tier1Gain()*100, tp.tier1Pct()*100, gain*100)));
                state.setLevel(p.code(), 1);
            }
        }

        // ── 3. 策略卖出意图 ──
        for (var sc : intent.sells) {
            if (exited.contains(sc.position().code())) continue;
            targets.add(PortfolioTarget.exit(sc.position().code(), sc.position().name(),
                sc.reason(), sc.detail()));
            exited.add(sc.position().code());
            state.reset(sc.position().code());
        }

        // ── 3.5 策略加仓/减仓意图（越跌越买 / 确认期满仓 / 择时降险减仓）──
        for (var ac : intent.adds) {
            String code = ac.position().code();
            if (exited.contains(code)) continue;
            boolean hasReduceToday = targets.stream().anyMatch(
                t -> t.code().equals(code) && t.action() == PortfolioTarget.TargetAction.REDUCE);
            if (hasReduceToday) continue;  // 同日既减又加 → 以减为准
            if (ac.deltaRatio() == 0) continue;
            if (ac.deltaRatio() > 0) {
                targets.add(PortfolioTarget.adjust(code, ac.position().name(),
                    PortfolioTarget.TargetAction.ADD, ac.deltaRatio(), ac.tag()));
            } else {
                // 负 deltaRatio = 减仓（择时降险），绝对值 = 减仓比例
                targets.add(PortfolioTarget.adjust(code, ac.position().name(),
                    PortfolioTarget.TargetAction.REDUCE, -ac.deltaRatio(), ac.tag()));
            }
        }

        // ── 4. 槽位计算 ──
        int active = ctx.holdings().size() - exited.size();
        int slots = Math.max(0, Math.min(tp.holdCount(), intent.targetCount) - active);

        // ── 5. 策略买入意图（按入场模式；不做无门槛补位 — 门槛由策略自决）──
        for (var bc : intent.buys) {
            if (slots <= 0) break;
            String code = bc.score().code();
            if (held.contains(code) || exited.contains(code)) continue;
            if (ctx.snapshot().price(code) <= 0) continue;
            targets.add(PortfolioTarget.enter(code, bc.score().name(), bc.mode(), bc.tag()));
            held.add(code); slots--;
            state.reset(code);
        }

        return targets;
    }
}
